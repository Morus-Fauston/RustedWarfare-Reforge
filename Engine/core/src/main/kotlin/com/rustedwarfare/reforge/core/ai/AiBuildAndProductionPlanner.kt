package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.CancelProductionAction
import com.rustedwarfare.reforge.core.sim.FactoryQueueObservation
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.ResumeConstructionAction
import com.rustedwarfare.reforge.core.sim.StopAction
import com.rustedwarfare.reforge.core.sim.UnitAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.UpgradeAction
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Optional tactical threat hints fed from the combat/recon module (`ENG-P022-004`) into
 * [AiBuildAndProductionPlanner] to bias anti-air/counter production and rally vectors.
 */
data class AiTacticalProductionHints(
    val enemyAirThreatWeight: Double = 0.0,
    val enemySubThreatWeight: Double = 0.0,
    val preferredCounterDomain: AiCombatDomain? = null,
    val primaryFrontTarget: Position? = null,
) {
    companion object {
        val NONE = AiTacticalProductionHints()
    }
}

private data class PendingBuildIntent(
    val actionId: String,
    val builderId: String,
    val buildingTypeId: String,
    val target: Position,
    val footprintCells: List<Pair<Int, Int>>,
    val issuedStep: Long,
    var lastBuilderPosition: Position,
    var lastProgressStep: Long,
)

/**
 * Autonomous `P0–P4` construction, upgrade, safe-rally, and domain-weighted production planner
 * (`ENG-P022-003` / `SPEC §3.2`–`§3.3`).
 *
 * Strictly zero hardcoded unit IDs, zero fog maphack, and resilient against blocked/contested
 * placement sites via per-cell exponential cooldown blacklisting.
 */
class AiBuildAndProductionPlanner(
    val placementAdvisor: AiPlacementAdvisor = AiPlacementAdvisor(),
) {
    private val pendingBuildsByBuilderId = LinkedHashMap<String, PendingBuildIntent>()
    private val siteFailureCounts = HashMap<Long, Int>()
    private val siteCooldownUntilStep = HashMap<Long, Long>()
    private val lastRallyFrontTargetByFactory = HashMap<String, Position?>()
    private var cachedDomainProfile: AiDomainProfile? = null
    private var lastDomainRefreshStep: Long = Long.MIN_VALUE
    private var nonceCounter: Long = 0L

    internal fun activeCooldownCellCount(): Int = siteCooldownUntilStep.size

    private fun nextHex32Nonce(context: AiMatchContext, stepIndex: Long): String {
        nonceCounter += 1L
        val hi = context.random.nextLong() xor stepIndex
        val lo = context.random.nextLong() xor nonceCounter
        return buildString(32) {
            append(java.lang.Long.toUnsignedString(hi, 16).padStart(16, '0'))
            append(java.lang.Long.toUnsignedString(lo, 16).padStart(16, '0'))
        }
    }

    /**
     * Executes slow-cadence `P0–P4` construction, foundation assist, building upgrades,
     * safe rally configuration, and unit production.
     */
    fun runEconomyAndBuildStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
        hints: AiTacticalProductionHints = AiTacticalProductionHints.NONE,
    ) {
        val defs = context.unitDefinitions
        val ownAlive = observation.units.filter { it.alive && it.ownerPlayerId == context.playerId }
        if (ownAlive.isEmpty()) return

        val ownBuilders = ArrayList<UnitObservation>()
        val ownCompletedCommandBases = ArrayList<UnitObservation>()
        val ownCompletedFactories = ArrayList<UnitObservation>()
        val ownAllFactories = ArrayList<UnitObservation>()
        val ownUnfinishedBuildings = ArrayList<UnitObservation>()
        val ownExtractors = ArrayList<UnitObservation>()
        val ownGenerators = ArrayList<UnitObservation>()
        val ownAaTurrets = ArrayList<UnitObservation>()
        val ownGroundTurrets = ArrayList<UnitObservation>()
        val ownRepairBays = ArrayList<UnitObservation>()
        val ownNukeLaunchers = ArrayList<UnitObservation>()
        val ownAntiNukes = ArrayList<UnitObservation>()

        val extractorIds = roster.extractors.mapTo(HashSet()) { it.unitId }
        val generatorIds = roster.passiveGenerators.mapTo(HashSet()) { it.unitId }
        val aaTurretIds = roster.antiAirTurrets.mapTo(HashSet()) { it.unitId }
        val groundTurretIds = (roster.groundTurrets + roster.pointDefenseBuildings).mapTo(HashSet()) { it.unitId }
        val repairBayIds = roster.repairBays.mapTo(HashSet()) { it.unitId }
        val nukeIds = roster.nukeLaunchers.mapTo(HashSet()) { it.unitId }
        val antiNukeIds = roster.antiNukeInterceptors.mapTo(HashSet()) { it.unitId }
        val commandBaseIds = roster.commandBases.mapTo(HashSet()) { it.unitId }

        for (u in ownAlive) {
            val def = defs[u.typeId] ?: continue
            if (def.attachmentModule != null) continue
            if (def.building == null && def.builder != null && def.movement.type != MovementType.NONE) {
                ownBuilders += u
            }
            if (def.building != null) {
                if (u.constructionProgress < 1f) {
                    ownUnfinishedBuildings += u
                }
                when {
                    u.typeId in commandBaseIds -> {
                        if (u.constructionProgress >= 1f) ownCompletedCommandBases += u
                    }
                    roster.factoryEntry(u.typeId) != null -> {
                        ownAllFactories += u
                        if (u.constructionProgress >= 1f) ownCompletedFactories += u
                    }
                    u.typeId in extractorIds -> ownExtractors += u
                    u.typeId in generatorIds -> ownGenerators += u
                    u.typeId in aaTurretIds -> ownAaTurrets += u
                    u.typeId in groundTurretIds -> ownGroundTurrets += u
                    u.typeId in repairBayIds -> ownRepairBays += u
                    u.typeId in nukeIds -> ownNukeLaunchers += u
                    u.typeId in antiNukeIds -> ownAntiNukes += u
                }
            }
        }

        // Graceful no-base pure-combat start fallback (`ENG-P022-003` §1 / `SPEC §3.4`)
        if (ownBuilders.isEmpty() && ownCompletedCommandBases.isEmpty() && ownCompletedFactories.isEmpty()) {
            return
        }

        val cancelledStuckBuilderIds = reconcilePendingBuildsAndCooldowns(context, observation, ownAlive, sink)

        val homeAnchor = resolveHomeAnchor(context, ownCompletedCommandBases, ownAllFactories, ownExtractors, ownBuilders)
        val domainProfile = resolveCurrentDomainProfile(context, roster, observation.stepIndex, homeAnchor)
        val budget = AiEconomyBudget.evaluate(context, roster, profile, observation)

        val factoryQueuesById = observation.factoryQueues.associateBy { it.factoryId }
        val upgradingBuildingIds = observation.upgradeQueues
            .filter { it.items.isNotEmpty() }
            .mapTo(HashSet()) { it.unitId }

        // Collect idle mobile builders and active in-transit build counts
        val busyBuilderIds = HashSet<String>()
        val inTransitCountsByType = HashMap<String, Int>()
        val activeCooldownCells = HashSet<Long>(siteCooldownUntilStep.keys)

        for (b in ownBuilders) {
            if (b.unitId in cancelledStuckBuilderIds) continue
            val hasBuildOrConstruct = b.tasks.any {
                it.kind == UnitTaskKind.BUILD || it.kind == UnitTaskKind.CONSTRUCT || it.kind == UnitTaskKind.RECLAIM
            }
            if (hasBuildOrConstruct) {
                busyBuilderIds += b.unitId
                for (t in b.tasks) {
                    if (t.kind == UnitTaskKind.BUILD && t.buildingTypeId != null) {
                        inTransitCountsByType[t.buildingTypeId] = (inTransitCountsByType[t.buildingTypeId] ?: 0) + 1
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

        val idleBuilders = ownBuilders.filterTo(ArrayList()) { it.unitId !in busyBuilderIds }

        // Assist stalled/unfinished foundations first (`ENG-P022-003` §2 — zero additional credit cost)
        assistUnfinishedFoundations(
            context = context,
            observation = observation,
            ownBuilders = ownBuilders,
            idleBuilders = idleBuilders,
            unfinishedBuildings = ownUnfinishedBuildings,
            sink = sink,
        )

        // P0: Emergency 0-builder recovery — shared with medium-cadence step; freezes all P1-P4 spend while saving for 1st builder
        val p0Guard = ensureEmergencyBuilderOrFreezeSpend(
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
            configureSafeFactoryRallies(
                context = context,
                roster = roster,
                observation = observation,
                producers = ownCompletedFactories + ownCompletedCommandBases,
                factoryQueuesById = factoryQueuesById,
                frontTarget = hints.primaryFrontTarget,
                sink = sink,
            )
            return
        }
        var totalLiveOrQueuedBuilders = p0Guard.totalLiveOrQueuedBuilders

        fun countLiveAndPending(liveList: List<UnitObservation>, roleIds: Set<String>): Int =
            liveList.size + inTransitCountsByType.entries.sumOf { (tid, cnt) -> if (tid in roleIds) cnt else 0 }

        var totalExtractors = countLiveAndPending(ownExtractors, extractorIds)
        val allFactoryIds = roster.factories.mapTo(HashSet()) { it.unitId }
        var totalFactories = countLiveAndPending(ownAllFactories, allFactoryIds)

        // P1: Claim safe known resource pools with root extractors
        while (totalExtractors < profile.maxExtractors && idleBuilders.isNotEmpty()) {
            val placed = tryBuildExtractorOnPool(
                context = context,
                roster = roster,
                observation = observation,
                budget = budget,
                homeAnchor = homeAnchor,
                idleBuilders = idleBuilders,
                excludedCells = activeCooldownCells,
                sink = sink,
            )
            if (!placed) break
            totalExtractors += 1
            if (!budget.isHighFundsSurplus && totalExtractors >= 2 && totalFactories == 0) {
                // On standard $4,000 start, secure first 2 pools then immediately ensure first factory before grabbing distant pools
                break
            }
        }

        // Secondary builder ramp (especially important in $50,000 / INFINITE starts)
        val desiredBuilders = if (budget.isHighFundsSurplus) {
            profile.targetBuilders + profile.highFundsBonusBuilders
        } else {
            profile.targetBuilders
        }
        if (totalLiveOrQueuedBuilders < desiredBuilders) {
            val builderProducers = ownCompletedCommandBases.ifEmpty { ownCompletedFactories }
            val maxToQueue = if (budget.isHighFundsSurplus) 2 else 1
            var queuedNow = 0
            for (producer in builderProducers) {
                if (queuedNow >= maxToQueue || totalLiveOrQueuedBuilders >= desiredBuilders) break
                if (producer.unitId in upgradingBuildingIds) continue
                val fq = factoryQueuesById[producer.unitId]
                if ((fq?.items?.size ?: 0) >= 2) continue
                val pDef = defs[producer.typeId] ?: continue
                val bEntry = roster.builders.firstOrNull {
                    it.tier == AiUnitTier.T1 && it.unitId in pDef.production?.unitTypeIds.orEmpty()
                } ?: roster.builders.firstOrNull { it.unitId in pDef.production?.unitTypeIds.orEmpty() } ?: continue
                val burn = AiEconomyBudget.estimateProductionBurnPerSec(bEntry.definition, pDef.production?.speedMultiplier ?: 1f)
                if (!budget.canAuthorize(bEntry.introspection.cost, burn, AiSpendPriority.P2_ECONOMY_UPGRADE)) continue
                val res = sink.submit(
                    ProduceAction(
                        actionId = sink.nextActionId("ai-prod"),
                        actorPlayerId = context.playerId,
                        unitId = producer.unitId,
                        productionTypeId = bEntry.unitId,
                        unitNonce = nextHex32Nonce(context, observation.stepIndex),
                        world = sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    budget.recordImmediateSpend(bEntry.introspection.cost, burn)
                    totalLiveOrQueuedBuilders += 1
                    queuedNow += 1
                }
            }
        }

        // Core First Factory Guarantee before greedy P2 upgrades when 0 combat factories exist (with ordered category fallback)
        if (totalFactories == 0 && idleBuilders.isNotEmpty()) {
            val firstCandidates = selectDesiredRootFactories(roster, domainProfile, ownAllFactories, inTransitCountsByType, budget, profile)
            for (firstFacEntry in firstCandidates) {
                if (tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = firstFacEntry.unitId,
                        buildingDef = firstFacEntry.definition,
                        role = AiPlacementRole.FACTORY,
                        priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                        baseAnchor = homeAnchor,
                        threatTarget = hints.primaryFrontTarget,
                        idleBuilders = idleBuilders,
                        excludedCells = activeCooldownCells,
                        sink = sink,
                    )
                ) {
                    inTransitCountsByType[firstFacEntry.unitId] = (inTransitCountsByType[firstFacEntry.unitId] ?: 0) + 1
                    totalFactories += 1
                    break
                }
            }
        }

        // P2: Safe extractor upgrades (T1 -> T2 -> T3) & passive generators
        if (profile.maxExtractorUpgradeDepth > 0) {
            val completedExtractors = ownExtractors
                .filter { it.constructionProgress >= 1f && it.unitId !in upgradingBuildingIds }
                .sortedBy { u -> roster.extractors.firstOrNull { it.unitId == u.typeId }?.upgradeDepth ?: 0 }
            for (ext in completedExtractors) {
                val curDepth = roster.extractors.firstOrNull { it.unitId == ext.typeId }?.upgradeDepth ?: 0
                if (curDepth >= profile.maxExtractorUpgradeDepth) continue
                val edge = selectBestForwardUpgrade(roster, ext.typeId, profile.maxTechTier) ?: continue
                val burn = edge.price.toDouble() * edge.rate.toDouble() * BasicAiProfile.TICKS_PER_SECOND
                if (!budget.canAuthorize(edge.price, burn, AiSpendPriority.P2_ECONOMY_UPGRADE)) continue
                val res = sink.submit(
                    UpgradeAction(
                        actionId = sink.nextActionId("ai-upg"),
                        actorPlayerId = context.playerId,
                        unitId = ext.unitId,
                        upgradeId = edge.actionKey,
                        world = sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    budget.recordImmediateSpend(edge.price, burn)
                    upgradingBuildingIds += ext.unitId
                    if (!budget.isHighFundsSurplus) break
                }
            }
        }

        val totalGenerators = countLiveAndPending(ownGenerators, generatorIds)
        val hasUpgradedExtractor = ownExtractors.any { u ->
            (roster.extractors.firstOrNull { it.unitId == u.typeId }?.upgradeDepth ?: 0) > 0
        }
        val zeroExtractorsAvailable = totalExtractors == 0
        val minFactoriesBeforeGenerators = if (budget.isHighFundsSurplus) min(3, profile.targetBaseFactories) else 2
        val desiredGenerators = if (budget.isHighFundsSurplus && totalFactories >= minFactoriesBeforeGenerators) {
            profile.targetPassiveGenerators + 2
        } else if (!budget.isHighFundsSurplus &&
            totalFactories >= min(minFactoriesBeforeGenerators, if (zeroExtractorsAvailable) 1 else 2) &&
            (hasUpgradedExtractor || zeroExtractorsAvailable)
        ) {
            profile.targetPassiveGenerators
        } else {
            0
        }
        if (totalGenerators < desiredGenerators && idleBuilders.isNotEmpty()) {
            val rootGen = roster.rootPassiveGenerators.firstOrNull()
            if (rootGen != null) {
                tryConstructBuilding(
                    context = context,
                    roster = roster,
                    observation = observation,
                    budget = budget,
                    buildingEntryId = rootGen.unitId,
                    buildingDef = rootGen.definition,
                    role = AiPlacementRole.ECONOMY_GENERATOR,
                    priority = AiSpendPriority.P2_ECONOMY_UPGRADE,
                    baseAnchor = homeAnchor,
                    threatTarget = hints.primaryFrontTarget,
                    idleBuilders = idleBuilders,
                    excludedCells = activeCooldownCells,
                    sink = sink,
                )
            }
        }
        // Upgrade existing passive generators when cash allows
        for (gen in ownGenerators) {
            if (gen.constructionProgress < 1f || gen.unitId in upgradingBuildingIds) continue
            val curDepth = roster.passiveGenerators.firstOrNull { it.unitId == gen.typeId }?.upgradeDepth ?: 0
            if (curDepth >= profile.maxExtractorUpgradeDepth) continue
            val edge = selectBestForwardUpgrade(roster, gen.typeId, profile.maxTechTier) ?: continue
            val burn = edge.price.toDouble() * edge.rate.toDouble() * BasicAiProfile.TICKS_PER_SECOND
            if (!budget.canAuthorize(edge.price, burn, AiSpendPriority.P2_ECONOMY_UPGRADE)) continue
            val res = sink.submit(
                UpgradeAction(
                    actionId = sink.nextActionId("ai-upg"),
                    actorPlayerId = context.playerId,
                    unitId = gen.unitId,
                    upgradeId = edge.actionKey,
                    world = sink.world,
                ),
            )
            if (res is ActionResult.Accepted) {
                budget.recordImmediateSpend(edge.price, burn)
                upgradingBuildingIds += gen.unitId
                if (!budget.isHighFundsSurplus) break
            }
        }

        // P3: Domain-appropriate production factories, AA turrets, ground turrets, and repair bay
        // Prevent cheaper P3 expansions from perpetually starving P2's first T2 extractor upgrade once >= 1 factory & >= 2 pools exist
        val p2UpgradeSavingFloor = computeExtractorUpgradeSavingFloor(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            budget = budget,
            forBuildingExpansion = true,
            plannedOrLiveExtractorCount = totalExtractors,
        )
        val canSpendOnSecondaryP3: (Long) -> Boolean = { candidatePrice ->
            p2UpgradeSavingFloor <= 0.0 ||
                totalFactories == 0 ||
                (budget.unreservedCredits - candidatePrice.toDouble() >= p2UpgradeSavingFloor)
        }

        val desiredFactories = if (budget.isHighFundsSurplus) {
            profile.targetBaseFactories + profile.highFundsBonusFactories
        } else {
            profile.targetBaseFactories
        }
        while (totalFactories < desiredFactories && idleBuilders.isNotEmpty()) {
            val candidateFactories = selectDesiredRootFactories(roster, domainProfile, ownAllFactories, inTransitCountsByType, budget, profile)
            if (candidateFactories.isEmpty()) break
            var builtThisPass = false
            for (nextFac in candidateFactories) {
                if (!canSpendOnSecondaryP3(AiEconomyBudget.sitePriceOf(nextFac.definition))) continue
                val built = tryConstructBuilding(
                    context = context,
                    roster = roster,
                    observation = observation,
                    budget = budget,
                    buildingEntryId = nextFac.unitId,
                    buildingDef = nextFac.definition,
                    role = AiPlacementRole.FACTORY,
                    priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                    baseAnchor = homeAnchor,
                    threatTarget = hints.primaryFrontTarget,
                    idleBuilders = idleBuilders,
                    excludedCells = activeCooldownCells,
                    sink = sink,
                )
                if (built) {
                    inTransitCountsByType[nextFac.unitId] = (inTransitCountsByType[nextFac.unitId] ?: 0) + 1
                    totalFactories += 1
                    builtThisPass = true
                    break
                }
            }
            if (!builtThisPass) break
            if (!budget.isHighFundsSurplus) break
        }

        if (totalFactories >= 1 && idleBuilders.isNotEmpty()) {
            val desiredAa = profile.targetAntiAirTurrets + (if (hints.enemyAirThreatWeight > 0.25) 2 else 0)
            val totalAa = countLiveAndPending(ownAaTurrets, aaTurretIds)
            if (totalAa < desiredAa) {
                val rootAa = roster.rootAntiAirTurrets.firstOrNull()
                if (rootAa != null && (hints.enemyAirThreatWeight > 0.25 || canSpendOnSecondaryP3(AiEconomyBudget.sitePriceOf(rootAa.definition)))) {
                    val defenseAnchor = selectDefenseAnchor(homeAnchor, ownExtractors, hints.primaryFrontTarget)
                    tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = rootAa.unitId,
                        buildingDef = rootAa.definition,
                        role = AiPlacementRole.DEFENSE_OR_REPAIR,
                        priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                        baseAnchor = defenseAnchor,
                        threatTarget = hints.primaryFrontTarget,
                        idleBuilders = idleBuilders,
                        excludedCells = activeCooldownCells,
                        sink = sink,
                    )
                }
            }

            val totalGroundDef = countLiveAndPending(ownGroundTurrets, groundTurretIds)
            if (totalGroundDef < profile.targetGroundTurrets && idleBuilders.isNotEmpty()) {
                val rootTurret = roster.rootGroundTurrets.firstOrNull()
                if (rootTurret != null && canSpendOnSecondaryP3(AiEconomyBudget.sitePriceOf(rootTurret.definition))) {
                    val defenseAnchor = selectDefenseAnchor(homeAnchor, ownExtractors, hints.primaryFrontTarget)
                    tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = rootTurret.unitId,
                        buildingDef = rootTurret.definition,
                        role = AiPlacementRole.DEFENSE_OR_REPAIR,
                        priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                        baseAnchor = defenseAnchor,
                        threatTarget = hints.primaryFrontTarget,
                        idleBuilders = idleBuilders,
                        excludedCells = activeCooldownCells,
                        sink = sink,
                    )
                }
            }

            val totalRepairBays = countLiveAndPending(ownRepairBays, repairBayIds)
            if (totalRepairBays < profile.targetRepairBays && idleBuilders.isNotEmpty()) {
                val repairEntry = roster.repairBays.firstOrNull { it.isDirectlyConstructible }
                if (repairEntry != null && canSpendOnSecondaryP3(AiEconomyBudget.sitePriceOf(repairEntry.definition))) {
                    tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = repairEntry.unitId,
                        buildingDef = repairEntry.definition,
                        role = AiPlacementRole.DEFENSE_OR_REPAIR,
                        priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                        baseAnchor = homeAnchor,
                        threatTarget = hints.primaryFrontTarget,
                        idleBuilders = idleBuilders,
                        excludedCells = activeCooldownCells,
                        sink = sink,
                    )
                }
            }
        }

        // P4: Upgrade T2/T3 factories, build Experimental factory, and (when nukesEnabled) Strategic Silos
        // Never take our sole completed factory offline for a 40s upgrade on standard funds; wait until >= 2 factories exist
        val canSafelyUpgradeFactory = budget.isHighFundsSurplus ||
            (ownCompletedFactories.size >= 2 && totalExtractors >= 2)
        if (canSafelyUpgradeFactory) {
            for (fac in ownCompletedFactories) {
                if (fac.unitId in upgradingBuildingIds) continue
                val fq = factoryQueuesById[fac.unitId]
                if ((fq?.items?.size ?: 0) > 1 && !budget.isHighFundsSurplus) continue
                val edge = selectBestForwardUpgrade(roster, fac.typeId, profile.maxTechTier) ?: continue
                val burn = edge.price.toDouble() * edge.rate.toDouble() * BasicAiProfile.TICKS_PER_SECOND
                if (!budget.canAuthorize(edge.price, burn, AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC)) continue
                val res = sink.submit(
                    UpgradeAction(
                        actionId = sink.nextActionId("ai-upg"),
                        actorPlayerId = context.playerId,
                        unitId = fac.unitId,
                        upgradeId = edge.actionKey,
                        world = sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    budget.recordImmediateSpend(edge.price, burn)
                    upgradingBuildingIds += fac.unitId
                    if (!budget.isHighFundsSurplus) break
                }
            }
        }

        if (profile.allowExperimentalUnits && idleBuilders.isNotEmpty() &&
            (totalExtractors >= 2 || budget.isHighFundsSurplus)
        ) {
            val expFactories = roster.rootFactoriesForCategory(AiFactoryCategory.EXPERIMENTAL)
            val expIds = expFactories.mapTo(HashSet()) { it.unitId }
            val currentExpCount = ownAllFactories.count { it.typeId in expIds } +
                inTransitCountsByType.entries.sumOf { (tid, cnt) -> if (tid in expIds) cnt else 0 }
            if (currentExpCount == 0 && expFactories.isNotEmpty()) {
                val expFac = expFactories.first()
                tryConstructBuilding(
                    context = context,
                    roster = roster,
                    observation = observation,
                    budget = budget,
                    buildingEntryId = expFac.unitId,
                    buildingDef = expFac.definition,
                    role = AiPlacementRole.FACTORY,
                    priority = AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC,
                    baseAnchor = homeAnchor,
                    threatTarget = hints.primaryFrontTarget,
                    idleBuilders = idleBuilders,
                    excludedCells = activeCooldownCells,
                    sink = sink,
                )
            }
        }

        // Strict `noNukes` compliance: NEVER build nuke launchers or anti-nuke silos when `context.rules.noNukes == true`
        if (context.rules.nukesEnabled && idleBuilders.isNotEmpty()) {
            if (profile.allowAntiNuke && countLiveAndPending(ownAntiNukes, antiNukeIds) == 0) {
                val antiNuke = roster.antiNukeInterceptors.firstOrNull { it.isDirectlyConstructible }
                if (antiNuke != null) {
                    tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = antiNuke.unitId,
                        buildingDef = antiNuke.definition,
                        role = AiPlacementRole.STRATEGIC_SILO,
                        priority = AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC,
                        baseAnchor = homeAnchor,
                        threatTarget = hints.primaryFrontTarget,
                        idleBuilders = idleBuilders,
                        excludedCells = activeCooldownCells,
                        sink = sink,
                    )
                }
            }
            if (profile.allowOffensiveNukes && countLiveAndPending(ownNukeLaunchers, nukeIds) == 0 && idleBuilders.isNotEmpty()) {
                val nukeSilo = roster.nukeLaunchers.firstOrNull { it.isDirectlyConstructible }
                if (nukeSilo != null) {
                    tryConstructBuilding(
                        context = context,
                        roster = roster,
                        observation = observation,
                        budget = budget,
                        buildingEntryId = nukeSilo.unitId,
                        buildingDef = nukeSilo.definition,
                        role = AiPlacementRole.STRATEGIC_SILO,
                        priority = AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC,
                        baseAnchor = homeAnchor,
                        threatTarget = hints.primaryFrontTarget,
                        idleBuilders = idleBuilders,
                        excludedCells = activeCooldownCells,
                        sink = sink,
                    )
                }
            }
        }

        // Configure safe rally points and queue domain-weighted combat production
        runRallyAndProductionStep(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            sink = sink,
            budgetOverride = budget,
            domainOverride = domainProfile,
            hints = hints,
        )
    }

    /**
     * Medium-cadence factory safe-rally check & domain-weighted combat unit production (`ENG-P022-003` §3).
     */
    fun runRallyAndProductionStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
        budgetOverride: AiEconomyBudget? = null,
        domainOverride: AiDomainProfile? = null,
        hints: AiTacticalProductionHints = AiTacticalProductionHints.NONE,
    ) {
        val defs = context.unitDefinitions
        val ownCompletedFactories = ArrayList<UnitObservation>()
        val ownCompletedCommandBases = ArrayList<UnitObservation>()
        val commandBaseIds = roster.commandBases.mapTo(HashSet()) { it.unitId }
        var liveBuilderCount = 0

        for (u in observation.units) {
            if (!u.alive || u.ownerPlayerId != context.playerId) continue
            val def = defs[u.typeId] ?: continue
            if (def.attachmentModule == null && def.building == null && def.builder != null && def.movement.type != MovementType.NONE) {
                liveBuilderCount += 1
            }
            if (u.constructionProgress < 1f) continue
            if (u.typeId in commandBaseIds) {
                ownCompletedCommandBases += u
            } else if (roster.factoryEntry(u.typeId) != null) {
                ownCompletedFactories += u
            }
        }
        if (ownCompletedFactories.isEmpty() && ownCompletedCommandBases.isEmpty()) return

        val budget = budgetOverride ?: AiEconomyBudget.evaluate(context, roster, profile, observation)
        val homeAnchor = ownCompletedCommandBases.firstOrNull()?.position
            ?: ownCompletedFactories.firstOrNull()?.position
            ?: context.initialSpawnPointsByPlayer[context.playerId]?.firstOrNull()
            ?: Position(0.0, 0.0)
        val domainProfile = domainOverride ?: resolveCurrentDomainProfile(context, roster, observation.stepIndex, homeAnchor)

        val factoryQueuesById = observation.factoryQueues.associateBy { it.factoryId }
        val upgradingIds = observation.upgradeQueues.filter { it.items.isNotEmpty() }.mapTo(HashSet()) { it.unitId }

        // 1. Ensure safe forward rally point on all rally-capable production buildings (free command)
        configureSafeFactoryRallies(
            context = context,
            roster = roster,
            observation = observation,
            producers = ownCompletedFactories + ownCompletedCommandBases,
            factoryQueuesById = factoryQueuesById,
            frontTarget = hints.primaryFrontTarget,
            sink = sink,
        )

        // 1.5 Shared P0 0-builder emergency guard: prevent medium-cadence combat production from starving builder recovery
        if (budgetOverride == null) {
            val p0Guard = ensureEmergencyBuilderOrFreezeSpend(
                context = context,
                roster = roster,
                observation = observation,
                budget = budget,
                liveBuilderCount = liveBuilderCount,
                producers = ownCompletedCommandBases + ownCompletedFactories,
                factoryQueuesById = factoryQueuesById,
                upgradingBuildingIds = upgradingIds,
                sink = sink,
            )
            if (p0Guard.freezeNonEmergencySpend) {
                return
            }
        }

        // 2. Domain-weighted combat unit production across completed factories
        // Reserve savings window when an un-upgraded extractor is ready to step up (`T1 -> T2`) and we already have baseline defense units
        val extractorUpgradeSavingFloor: Double = computeExtractorUpgradeSavingFloor(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            budget = budget,
            forBuildingExpansion = false,
            plannedOrLiveExtractorCount = 0,
        )
        val maxQueueDepth = if (budget.isHighFundsSurplus) {
            profile.highFundsFactoryQueueDepth
        } else {
            profile.maxFactoryQueueDepth
        }
        val orderedFactories = ownCompletedFactories.sortedBy { factoryQueuesById[it.unitId]?.items?.size ?: 0 }
        for (fac in orderedFactories) {
            if (fac.unitId in upgradingIds) continue
            val fDef = defs[fac.typeId] ?: continue
            val curQueueSize = factoryQueuesById[fac.unitId]?.items?.size ?: 0
            if (curQueueSize >= maxQueueDepth) continue

            val toQueueCount = if (budget.isHighFundsSurplus) min(2, maxQueueDepth - curQueueSize) else 1
            for (slot in 0 until toQueueCount) {
                val isFirstIdleSlot = (curQueueSize + slot) == 0
                val candidate = chooseCombatProductForFactory(
                    context = context,
                    roster = roster,
                    profile = profile,
                    domainProfile = domainProfile,
                    factoryDef = fDef,
                    budget = budget,
                    hints = hints,
                    savingFloor = extractorUpgradeSavingFloor,
                    isIdleProducerFirstSlot = isFirstIdleSlot,
                ) ?: break
                val burn = AiEconomyBudget.estimateProductionBurnPerSec(
                    candidate.definition,
                    fDef.production?.speedMultiplier ?: 1f,
                )
                val res = sink.submit(
                    ProduceAction(
                        actionId = sink.nextActionId("ai-prod"),
                        actorPlayerId = context.playerId,
                        unitId = fac.unitId,
                        productionTypeId = candidate.unitId,
                        unitNonce = nextHex32Nonce(context, observation.stepIndex),
                        world = sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    budget.recordImmediateSpend(candidate.introspection.cost, burn)
                } else {
                    break
                }
            }
        }
    }

    private fun configureSafeFactoryRallies(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        producers: List<UnitObservation>,
        factoryQueuesById: Map<String, FactoryQueueObservation>,
        frontTarget: Position?,
        sink: AiCommandSink,
    ) {
        val defs = context.unitDefinitions
        for (fac in producers) {
            val fDef = defs[fac.typeId] ?: continue
            if (fDef.production?.rallyEnabled != true) continue
            val currentRally = factoryQueuesById[fac.unitId]?.rally ?: fac.factoryRally
            val hasRecordedFront = lastRallyFrontTargetByFactory.containsKey(fac.unitId)
            val prevFront = lastRallyFrontTargetByFactory[fac.unitId]
            val frontShifted = when {
                !hasRecordedFront -> true
                prevFront == null && frontTarget != null -> true
                prevFront != null && frontTarget == null -> false
                prevFront != null && frontTarget != null ->
                    hypot(frontTarget.x - prevFront.x, frontTarget.y - prevFront.y) > 480.0
                else -> false
            }
            if (currentRally == null || frontShifted) {
                val safeRally = placementAdvisor.computeSafeRallyPosition(
                    context = context,
                    roster = roster,
                    observation = observation,
                    factoryTypeId = fac.typeId,
                    factoryPosition = fac.position,
                    threatTarget = frontTarget,
                )
                if (currentRally == null || hypot(safeRally.x - currentRally.x, safeRally.y - currentRally.y) > 16.0) {
                    val res = sink.submit(
                        UnitAction(
                            actionId = sink.nextActionId("ai-rally"),
                            actorPlayerId = context.playerId,
                            unitId = fac.unitId,
                            actionName = "setRally",
                            world = sink.world,
                            target = safeRally,
                        ),
                    )
                    if (res is ActionResult.Accepted) {
                        lastRallyFrontTargetByFactory[fac.unitId] = frontTarget
                    }
                } else {
                    lastRallyFrontTargetByFactory[fac.unitId] = frontTarget
                }
            }
        }
    }

    private data class P0BuilderGuardResult(
        val totalLiveOrQueuedBuilders: Int,
        val freezeNonEmergencySpend: Boolean,
    )

    private fun ensureEmergencyBuilderOrFreezeSpend(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        liveBuilderCount: Int,
        producers: List<UnitObservation>,
        factoryQueuesById: Map<String, FactoryQueueObservation>,
        upgradingBuildingIds: Set<String>,
        sink: AiCommandSink,
    ): P0BuilderGuardResult {
        val defs = context.unitDefinitions
        val ownProducerIds = producers.mapTo(HashSet()) { it.unitId }
        val builderTypeIds = roster.builders.mapTo(HashSet()) { it.unitId }
        val queuedBuilderCount = observation.factoryQueues.sumOf { fq ->
            fq.items.count { it.typeId in builderTypeIds }
        }
        val currentTotal = liveBuilderCount + queuedBuilderCount
        if (currentTotal > 0) {
            return P0BuilderGuardResult(currentTotal, freezeNonEmergencySpend = false)
        }

        val capablePairs = ArrayList<Pair<UnitObservation, AiBuilderRoleEntry>>()
        for (producer in producers) {
            if (producer.unitId in upgradingBuildingIds) continue
            val pDef = defs[producer.typeId] ?: continue
            val prodIds = pDef.production?.unitTypeIds ?: continue
            val cheapestBuilder = roster.builders
                .filter { it.unitId in prodIds }
                .minByOrNull { it.introspection.cost } ?: continue
            capablePairs += producer to cheapestBuilder
        }
        if (capablePairs.isEmpty()) {
            return P0BuilderGuardResult(0, freezeNonEmergencySpend = false)
        }
        capablePairs.sortBy { it.second.introspection.cost }

        val (bestProducer, builderCandidate) = capablePairs.first()
        val pDef = defs.getValue(bestProducer.typeId)
        val burn = AiEconomyBudget.estimateProductionBurnPerSec(
            builderCandidate.definition,
            pDef.production?.speedMultiplier ?: 1f,
        )

        // If upfront cash is short and ANY own factory queue holds non-builder items, cancel 1 tail item to free cash
        if (!budget.canAuthorize(builderCandidate.introspection.cost, burn, AiSpendPriority.P0_EMERGENCY_BUILDER)) {
            val donorQueue = observation.factoryQueues.firstOrNull { fq ->
                fq.factoryId in ownProducerIds && fq.items.any { it.typeId !in builderTypeIds }
            }
            if (donorQueue != null) {
                val tailItem = donorQueue.items.last { it.typeId !in builderTypeIds }
                val cxlRes = sink.submit(
                    CancelProductionAction(
                        actionId = sink.nextActionId("ai-cxl"),
                        actorPlayerId = context.playerId,
                        unitId = donorQueue.factoryId,
                        productionTypeId = tailItem.typeId,
                        world = sink.world,
                    ),
                )
                if (cxlRes is ActionResult.Accepted) {
                    val tailDef = defs[tailItem.typeId]
                    val refund = tailDef?.build?.price ?: tailDef?.construction?.price ?: 0L
                    budget.recordImmediateRefund(refund)
                }
            }
        }

        if (budget.canAuthorize(builderCandidate.introspection.cost, burn, AiSpendPriority.P0_EMERGENCY_BUILDER)) {
            val res = sink.submit(
                ProduceAction(
                    actionId = sink.nextActionId("ai-prod"),
                    actorPlayerId = context.playerId,
                    unitId = bestProducer.unitId,
                    productionTypeId = builderCandidate.unitId,
                    unitNonce = nextHex32Nonce(context, observation.stepIndex),
                    world = sink.world,
                ),
            )
            if (res is ActionResult.Accepted) {
                budget.recordImmediateSpend(builderCandidate.introspection.cost, burn)
                return P0BuilderGuardResult(1, freezeNonEmergencySpend = false)
            }
        }

        // 0 builders live/queued, a capable producer exists, and cash is still accumulating toward builder cost:
        // strictly freeze all P1-P4 and combat unit spend so cheap units never starve builder recovery.
        return P0BuilderGuardResult(0, freezeNonEmergencySpend = true)
    }

    private fun assistUnfinishedFoundations(
        context: AiMatchContext,
        observation: PlayerObservation,
        ownBuilders: List<UnitObservation>,
        idleBuilders: MutableList<UnitObservation>,
        unfinishedBuildings: List<UnitObservation>,
        sink: AiCommandSink,
    ) {
        if (unfinishedBuildings.isEmpty() || idleBuilders.isEmpty()) return
        val defs = context.unitDefinitions
        val activeWorkersPerFoundation = HashMap<String, Int>()
        for (b in ownBuilders) {
            for (t in b.tasks) {
                if (t.kind == UnitTaskKind.CONSTRUCT && t.targetUnitId != null) {
                    activeWorkersPerFoundation[t.targetUnitId] =
                        (activeWorkersPerFoundation[t.targetUnitId] ?: 0) + 1
                }
            }
        }

        for (foundation in unfinishedBuildings) {
            if (idleBuilders.isEmpty()) break
            val fDef = defs[foundation.typeId] ?: continue
            val currentWorkers = activeWorkersPerFoundation[foundation.unitId] ?: 0
            val fPrice = AiEconomyBudget.sitePriceOf(fDef)
            val desiredWorkers = if (fPrice >= 2_500L && idleBuilders.size >= 2) 2 else 1
            if (currentWorkers >= desiredWorkers) continue

            val helper = idleBuilders
                .filter { b -> defs[b.typeId]?.canConstruct(fDef) == true }
                .minByOrNull { b -> hypot(b.position.x - foundation.position.x, b.position.y - foundation.position.y) }
                ?: continue
            val res = sink.submit(
                ResumeConstructionAction(
                    actionId = sink.nextActionId("ai-res"),
                    actorPlayerId = context.playerId,
                    unitId = helper.unitId,
                    targetUnitId = foundation.unitId,
                    world = sink.world,
                ),
            )
            if (res is ActionResult.Accepted) {
                idleBuilders.remove(helper)
                activeWorkersPerFoundation[foundation.unitId] = currentWorkers + 1
            }
        }
    }

    private fun tryBuildExtractorOnPool(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        homeAnchor: Position,
        idleBuilders: MutableList<UnitObservation>,
        excludedCells: MutableSet<Long>,
        sink: AiCommandSink,
    ): Boolean {
        val defs = context.unitDefinitions
        val extEntry = roster.rootExtractors.firstOrNull { entry ->
            idleBuilders.any { b -> defs[b.typeId]?.canConstruct(entry.definition) == true }
        } ?: return false
        val price = AiEconomyBudget.sitePriceOf(extEntry.definition)
        val burn = AiEconomyBudget.estimateConstructionBurnPerSec(extEntry.definition)
        if (!budget.canAuthorize(price, burn, AiSpendPriority.P1_RESOURCE_EXTRACTOR)) return false

        val capableIds = idleBuilders
            .filter { b -> defs[b.typeId]?.canConstruct(extEntry.definition) == true }
            .mapTo(HashSet()) { it.unitId }
        val poolCand = placementAdvisor.selectResourcePoolCandidates(
            context = context,
            observation = observation,
            extractorTypeId = extEntry.unitId,
            baseAnchor = homeAnchor,
            constructorUnitIds = capableIds,
            excludedCells = excludedCells,
        ).firstOrNull() ?: return false

        val landTerrain = context.navigationTerrain(MovementType.LAND)
        val chosenBuilder = idleBuilders
            .filter { b ->
                val bDef = defs[b.typeId] ?: return@filter false
                if (!bDef.canConstruct(extEntry.definition)) return@filter false
                if (bDef.movement.type == MovementType.LAND) {
                    val bc = AiDomainProfile.worldToCol(b.position.x, observation.tileWidth, observation.mapWidthTiles)
                    val br = AiDomainProfile.worldToRow(b.position.y, observation.tileHeight, observation.mapHeightTiles)
                    landTerrain.isConnected(bc, br, poolCand.column, poolCand.row, 1)
                } else true
            }
            .minByOrNull { b -> hypot(b.position.x - poolCand.position.x, b.position.y - poolCand.position.y) }
            ?: return false

        val actionId = sink.nextActionId("ai-bld")
        val res = sink.submit(
            BuildAction(
                actionId = actionId,
                actorPlayerId = context.playerId,
                unitId = chosenBuilder.unitId,
                buildingTypeId = extEntry.unitId,
                target = poolCand.position,
                buildingNonce = nextHex32Nonce(context, observation.stepIndex),
                world = sink.world,
            ),
        )
        return if (res is ActionResult.Accepted) {
            val cellKey = AiPlacementAdvisor.packCell(poolCand.column, poolCand.row)
            excludedCells += cellKey
            idleBuilders.remove(chosenBuilder)
            budget.recordInTransitBuildReservation(price, burn)
            pendingBuildsByBuilderId[chosenBuilder.unitId] = PendingBuildIntent(
                actionId = actionId,
                builderId = chosenBuilder.unitId,
                buildingTypeId = extEntry.unitId,
                target = poolCand.position,
                footprintCells = listOf(poolCand.column to poolCand.row),
                issuedStep = observation.stepIndex,
                lastBuilderPosition = chosenBuilder.position,
                lastProgressStep = observation.stepIndex,
            )
            true
        } else {
            recordSiteFailure(listOf(poolCand.column to poolCand.row), observation.stepIndex, includeHalo = false)
            excludedCells += AiPlacementAdvisor.packCell(poolCand.column, poolCand.row)
            false
        }
    }

    private fun tryConstructBuilding(
        context: AiMatchContext,
        roster: AiRosterIndex,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        buildingEntryId: String,
        buildingDef: UnitDefinition,
        role: AiPlacementRole,
        priority: AiSpendPriority,
        baseAnchor: Position,
        threatTarget: Position?,
        idleBuilders: MutableList<UnitObservation>,
        excludedCells: MutableSet<Long>,
        sink: AiCommandSink,
    ): Boolean {
        val defs = context.unitDefinitions
        val capableBuilders = idleBuilders.filter { b -> defs[b.typeId]?.canConstruct(buildingDef) == true }
        if (capableBuilders.isEmpty()) return false

        val price = AiEconomyBudget.sitePriceOf(buildingDef)
        val burn = AiEconomyBudget.estimateConstructionBurnPerSec(buildingDef, defs[capableBuilders.first().typeId])
        if (!budget.canAuthorize(price, burn, priority)) return false

        val capableIds = capableBuilders.mapTo(HashSet()) { it.unitId }
        val placement = placementAdvisor.selectBuildingPlacement(
            context = context,
            roster = roster,
            observation = observation,
            buildingTypeId = buildingEntryId,
            baseAnchor = baseAnchor,
            role = role,
            threatDirectionTarget = threatTarget,
            constructorUnitIds = capableIds,
            excludedCells = excludedCells,
        ) ?: return false

        val chosenBuilder = selectBestConnectedBuilder(
            context = context,
            observation = observation,
            buildingDef = buildingDef,
            placement = placement,
            capableBuilders = capableBuilders,
        ) ?: return false

        val actionId = sink.nextActionId("ai-bld")
        val res = sink.submit(
            BuildAction(
                actionId = actionId,
                actorPlayerId = context.playerId,
                unitId = chosenBuilder.unitId,
                buildingTypeId = buildingEntryId,
                target = placement.position,
                buildingNonce = nextHex32Nonce(context, observation.stepIndex),
                world = sink.world,
            ),
        )
        return if (res is ActionResult.Accepted) {
            for ((c, r) in placement.footprintCells) {
                excludedCells += AiPlacementAdvisor.packCell(c, r)
            }
            idleBuilders.remove(chosenBuilder)
            budget.recordInTransitBuildReservation(price, burn)
            pendingBuildsByBuilderId[chosenBuilder.unitId] = PendingBuildIntent(
                actionId = actionId,
                builderId = chosenBuilder.unitId,
                buildingTypeId = buildingEntryId,
                target = placement.position,
                footprintCells = placement.footprintCells,
                issuedStep = observation.stepIndex,
                lastBuilderPosition = chosenBuilder.position,
                lastProgressStep = observation.stepIndex,
            )
            true
        } else {
            recordSiteFailure(placement.footprintCells, observation.stepIndex, includeHalo = true)
            for ((c, r) in placement.footprintCells) {
                excludedCells += AiPlacementAdvisor.packCell(c, r)
            }
            false
        }
    }

    private fun selectBestConnectedBuilder(
        context: AiMatchContext,
        observation: PlayerObservation,
        buildingDef: UnitDefinition,
        placement: AiPlacementCandidate,
        capableBuilders: List<UnitObservation>,
    ): UnitObservation? {
        if (capableBuilders.isEmpty()) return null
        if (capableBuilders.size == 1) return capableBuilders.first()
        val defs = context.unitDefinitions
        val tw = observation.tileWidth
        val th = observation.tileHeight
        val w = observation.mapWidthTiles
        val h = observation.mapHeightTiles
        val targetCol = placement.footprintCells.firstOrNull()?.first ?: AiDomainProfile.worldToCol(placement.position.x, tw, w)
        val targetRow = placement.footprintCells.firstOrNull()?.second ?: AiDomainProfile.worldToRow(placement.position.y, th, h)
        val isWaterFoundation = buildingDef.foundationMovementType == MovementType.WATER
        val landTerrain = context.navigationTerrain(MovementType.LAND)
        val waterTerrain = context.navigationTerrain(MovementType.WATER)

        val reachable = capableBuilders.filter { b ->
            val moveType = defs[b.typeId]?.movement?.type ?: MovementType.LAND
            val bc = AiDomainProfile.worldToCol(b.position.x, tw, w)
            val br = AiDomainProfile.worldToRow(b.position.y, th, h)
            when (moveType) {
                MovementType.AIR, MovementType.HOVER, MovementType.OVER_CLIFF_WATER -> true
                MovementType.WATER -> {
                    if (isWaterFoundation) {
                        waterTerrain.isConnected(bc, br, targetCol, targetRow, 1)
                    } else {
                        (-4..4).any { dy ->
                            (-4..4).any { dx ->
                                val wc = targetCol + dx
                                val wr = targetRow + dy
                                wc in 0 until w && wr in 0 until h && waterTerrain.isConnected(bc, br, wc, wr, 1)
                            }
                        }
                    }
                }
                MovementType.LAND, MovementType.OVER_CLIFF, MovementType.NONE -> {
                    if (!isWaterFoundation) {
                        landTerrain.isConnected(bc, br, targetCol, targetRow, 1)
                    } else {
                        (-4..4).any { dy ->
                            (-4..4).any { dx ->
                                val lc = targetCol + dx
                                val lr = targetRow + dy
                                lc in 0 until w && lr in 0 until h && landTerrain.isConnected(bc, br, lc, lr, 1)
                            }
                        }
                    }
                }
            }
        }
        return reachable.ifEmpty { capableBuilders }.minByOrNull { b ->
            hypot(b.position.x - placement.position.x, b.position.y - placement.position.y)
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
                // Isolated island / cross-sea map: prioritize SEA and AIR, with ordered fallback to AIR / amphibious LAND
                // whenever tight coastal geometry cannot fit a seaFactory footprint (`B-01`).
                buildList {
                    if (seaCount == 0) add(AiFactoryCategory.SEA)
                    if (airCount == 0) add(AiFactoryCategory.AIR)
                    if (seaCount <= airCount) {
                        add(AiFactoryCategory.SEA)
                        add(AiFactoryCategory.AIR)
                    } else {
                        add(AiFactoryCategory.AIR)
                        add(AiFactoryCategory.SEA)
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
                // Pure land map (`allowSeaFactory == false`): NEVER build SEA factories!
                buildList {
                    if (landCount == 0) add(AiFactoryCategory.LAND)
                    if (airCount == 0 && (landCount >= 1 || budget.isHighFundsSurplus)) add(AiFactoryCategory.AIR)
                    if (mechCount == 0 && (landCount >= 1 || budget.isHighFundsSurplus)) add(AiFactoryCategory.MECH_OR_SPECIAL)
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

    private fun chooseCombatProductForFactory(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        domainProfile: AiDomainProfile,
        factoryDef: UnitDefinition,
        budget: AiEconomyBudget,
        hints: AiTacticalProductionHints,
        savingFloor: Double,
        isIdleProducerFirstSlot: Boolean,
    ): AiCombatUnitEntry? {
        val prodIds = factoryDef.production?.unitTypeIds ?: return null
        val speedMult = factoryDef.production.speedMultiplier
        val scored = ArrayList<Pair<AiCombatUnitEntry, Double>>(prodIds.size)
        var totalWeight = 0.0

        for (pid in prodIds) {
            val entry = roster.combatEntry(pid) ?: continue
            if (entry.isDedicatedScout) continue
            if (entry.tier.level > profile.maxTechTier.level) continue
            if (entry.tier == AiUnitTier.EXPERIMENTAL && !profile.allowExperimentalUnits) continue
            if (!domainProfile.allowOffensiveLandProduction && entry.domain == AiCombatDomain.LAND) continue

            val domWeight = domainProfile.weightFor(entry.domain)
            if (domWeight <= 0.0 && entry.domain != AiCombatDomain.AMPHIBIOUS && entry.domain != AiCombatDomain.AIR) {
                continue
            }

            if (savingFloor > 0.0 &&
                budget.unreservedCredits - entry.introspection.cost.toDouble() < savingFloor
            ) {
                continue
            }

            val burn = AiEconomyBudget.estimateProductionBurnPerSec(entry.definition, speedMult)
            val priority = if (entry.tier == AiUnitTier.EXPERIMENTAL) {
                AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC
            } else {
                AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION
            }
            if (!budget.canAuthorize(entry.introspection.cost, burn, priority, isIdleProducerFirstSlot)) {
                continue
            }

            var weight = max(0.15, domWeight) * max(0.1, entry.costEfficiencyScore)
            if (entry.introspection.fogOfWarSightRange >= 20 && entry.costEfficiencyScore < 0.65) {
                // De-emphasize high-vision low-combat-efficiency recon units in mainline army production
                weight *= 0.22
            }
            if (entry.tier.level >= 2 && budget.unreservedCredits >= entry.introspection.cost * 1.8) {
                weight *= (1.0 + (entry.tier.level - 1) * 0.45)
            }
            if (profile.enableThreatAntiAirBoost && hints.enemyAirThreatWeight > 0.15 && entry.canAttackAir) {
                weight *= (1.0 + hints.enemyAirThreatWeight * 2.2)
            }
            if (hints.enemySubThreatWeight > 0.15 && entry.canAttackUnderwater) {
                weight *= (1.0 + hints.enemySubThreatWeight * 2.0)
            }
            if (profile.enableDomainCounterComposition && hints.preferredCounterDomain == entry.domain) {
                weight *= 1.65
            }

            if (weight > 0.0 && weight.isFinite()) {
                scored += entry to weight
                totalWeight += weight
            }
        }

        if (scored.isEmpty() || totalWeight <= 0.0) return null
        if (scored.size == 1) return scored.first().first

        var roll = context.random.nextDouble() * totalWeight
        for ((entry, w) in scored) {
            roll -= w
            if (roll <= 0.0) return entry
        }
        return scored.last().first
    }

    private fun computeExtractorUpgradeSavingFloor(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        forBuildingExpansion: Boolean,
        plannedOrLiveExtractorCount: Int,
    ): Double {
        if (budget.isInfiniteBypass || budget.isHighFundsSurplus || profile.maxExtractorUpgradeDepth <= 0) {
            return 0.0
        }
        val extractorDepthById = roster.extractors.associate { it.unitId to it.upgradeDepth }
        if (extractorDepthById.isEmpty()) return 0.0

        val upgradingIds = observation.upgradeQueues.filter { it.items.isNotEmpty() }.mapTo(HashSet()) { it.unitId }
        var hasActiveExtractorUpgrade = false
        var liveExtractorCount = 0
        var completedExtractorCount = 0
        var upgradedExtractorCount = 0
        var minNextUpgradePrice: Long? = null
        var ownCombatCount = 0

        for (u in observation.units) {
            if (!u.alive || u.ownerPlayerId != context.playerId) continue
            val depth = extractorDepthById[u.typeId]
            if (depth != null) {
                liveExtractorCount += 1
                if (u.constructionProgress >= 1f) {
                    completedExtractorCount += 1
                    if (depth > 0) upgradedExtractorCount += 1
                } else if (depth > 0) {
                    upgradedExtractorCount += 1
                }
                if (u.unitId in upgradingIds) {
                    hasActiveExtractorUpgrade = true
                } else if (depth < profile.maxExtractorUpgradeDepth) {
                    val edge = selectBestForwardUpgrade(roster, u.typeId, profile.maxTechTier)
                    if (edge != null && (minNextUpgradePrice == null || edge.price < minNextUpgradePrice)) {
                        minNextUpgradePrice = edge.price
                    }
                }
            } else if (roster.combatEntry(u.typeId)?.isDedicatedScout == false) {
                ownCombatCount += 1
            }
        }
        if (minNextUpgradePrice == null && forBuildingExpansion) {
            val rootId = roster.rootExtractors.firstOrNull()?.unitId
            if (rootId != null) {
                minNextUpgradePrice = selectBestForwardUpgrade(roster, rootId, profile.maxTechTier)?.price
            }
        }
        if (hasActiveExtractorUpgrade || minNextUpgradePrice == null) return 0.0

        val targetThreshold = minNextUpgradePrice.toDouble() + profile.emergencyReserveCredits * 0.50
        if (forBuildingExpansion) {
            val effectiveExtractors = max(liveExtractorCount, plannedOrLiveExtractorCount)
            if (effectiveExtractors < 2) return 0.0
            if (upgradedExtractorCount == 0) return targetThreshold
            return if (budget.unreservedCredits >= minNextUpgradePrice * 0.45) targetThreshold else 0.0
        }

        if (completedExtractorCount < 2) return 0.0
        val queuedCombat = observation.factoryQueues.sumOf { it.items.size }
        val minUnitsBeforeSaving = if (upgradedExtractorCount == 0) 2 else 5
        if (ownCombatCount + queuedCombat < minUnitsBeforeSaving) return 0.0
        val startSavingFraction = if (upgradedExtractorCount == 0) 0.0 else 0.50
        return if (budget.unreservedCredits >= minNextUpgradePrice * startSavingFraction) targetThreshold else 0.0
    }

    private fun selectBestForwardUpgrade(
        roster: AiRosterIndex,
        sourceTypeId: String,
        maxTier: AiUnitTier,
    ): AiUpgradeEdge? {
        val edges = roster.forwardUpgradesFrom(sourceTypeId)
        if (edges.isEmpty()) return null
        return edges.firstOrNull { edge ->
            val targetBuilding = roster.extractors.firstOrNull { it.unitId == edge.targetTypeId }
                ?: roster.passiveGenerators.firstOrNull { it.unitId == edge.targetTypeId }
            val targetFactory = roster.factoryEntry(edge.targetTypeId)
            val tier = targetBuilding?.tier ?: targetFactory?.tier ?: AiUnitTier.T2
            tier.level <= maxTier.level
        }
    }

    private fun resolveHomeAnchor(
        context: AiMatchContext,
        commandBases: List<UnitObservation>,
        factories: List<UnitObservation>,
        extractors: List<UnitObservation>,
        builders: List<UnitObservation>,
    ): Position =
        commandBases.firstOrNull()?.position
            ?: factories.firstOrNull()?.position
            ?: context.initialSpawnPointsByPlayer[context.playerId]?.firstOrNull()
            ?: extractors.firstOrNull()?.position
            ?: builders.firstOrNull()?.position
            ?: Position(0.0, 0.0)

    private fun selectDefenseAnchor(
        homeAnchor: Position,
        extractors: List<UnitObservation>,
        frontTarget: Position?,
    ): Position {
        if (extractors.isEmpty() || frontTarget == null) return homeAnchor
        return extractors
            .filter { hypot(it.position.x - homeAnchor.x, it.position.y - homeAnchor.y) <= 520.0 }
            .minByOrNull { hypot(it.position.x - frontTarget.x, it.position.y - frontTarget.y) }
            ?.position ?: homeAnchor
    }

    private fun resolveCurrentDomainProfile(
        context: AiMatchContext,
        roster: AiRosterIndex,
        stepIndex: Long,
        homeAnchor: Position,
    ): AiDomainProfile {
        val cached = cachedDomainProfile
        if (cached != null && stepIndex - lastDomainRefreshStep < DOMAIN_REFRESH_INTERVAL_STEPS) {
            return cached
        }
        val refreshed = roster.refreshDomainProfile(context, listOf(homeAnchor))
        cachedDomainProfile = refreshed
        lastDomainRefreshStep = stepIndex
        return refreshed
    }

    private fun reconcilePendingBuildsAndCooldowns(
        context: AiMatchContext,
        observation: PlayerObservation,
        ownAlive: List<UnitObservation>,
        sink: AiCommandSink,
    ): Set<String> {
        val nowStep = observation.stepIndex
        val expiredIter = siteCooldownUntilStep.entries.iterator()
        while (expiredIter.hasNext()) {
            if (expiredIter.next().value <= nowStep) {
                expiredIter.remove()
            }
        }
        if (pendingBuildsByBuilderId.isEmpty()) return emptySet()

        val cancelledBuilderIds = HashSet<String>()
        val rejectedIds = observation.actionResults
            .filterIsInstance<ActionResult.Rejected>()
            .mapTo(HashSet()) { it.actionId }
        val unavailableWorkerIds = observation.events
            .filter { it.kind == "construction-unavailable" && it.unitId != null }
            .mapNotNullTo(HashSet()) { it.unitId }

        val ownById = ownAlive.associateBy { it.unitId }
        val iter = pendingBuildsByBuilderId.entries.iterator()
        while (iter.hasNext()) {
            val (_, pending) = iter.next()
            if (pending.actionId in rejectedIds || pending.builderId in unavailableWorkerIds) {
                recordSiteFailure(pending.footprintCells, nowStep, includeHalo = pending.footprintCells.size > 1)
                iter.remove()
                continue
            }
            val builder = ownById[pending.builderId]
            if (builder == null) {
                iter.remove()
                continue
            }
            val foundationCreated = ownAlive.any { u ->
                u.typeId == pending.buildingTypeId &&
                    hypot(u.position.x - pending.target.x, u.position.y - pending.target.y) <= 36.0
            }
            if (foundationCreated) {
                iter.remove()
                continue
            }
            val movedDist = hypot(
                builder.position.x - pending.lastBuilderPosition.x,
                builder.position.y - pending.lastBuilderPosition.y,
            )
            if (movedDist >= STALLED_BUILD_MIN_PROGRESS_WORLD) {
                pending.lastBuilderPosition = builder.position
                pending.lastProgressStep = nowStep
            }
            val stillAssigned = builder.tasks.any { t ->
                (t.kind == UnitTaskKind.BUILD && t.buildingTypeId == pending.buildingTypeId) ||
                    t.kind == UnitTaskKind.CONSTRUCT
            }
            if (!stillAssigned && nowStep - pending.issuedStep >= 4L) {
                // Task vanished without spawning the building (e.g. site blocked on arrival or retry timeout)
                recordSiteFailure(pending.footprintCells, nowStep, includeHalo = pending.footprintCells.size > 1)
                iter.remove()
            } else if (nowStep - pending.lastProgressStep > STALLED_BUILD_WALK_TIMEOUT_STEPS &&
                builder.tasks.none { it.kind == UnitTaskKind.CONSTRUCT }
            ) {
                // Builder jammed with < 8 world units progress for > 6s: stop it & blacklist the jammed site
                sink.submit(
                    StopAction(
                        actionId = sink.nextActionId("ai-stop-bld"),
                        actorPlayerId = context.playerId,
                        unitId = builder.unitId,
                        world = sink.world,
                    ),
                )
                cancelledBuilderIds += builder.unitId
                recordSiteFailure(pending.footprintCells, nowStep, includeHalo = pending.footprintCells.size > 1)
                iter.remove()
            }
        }
        return cancelledBuilderIds
    }

    private fun recordSiteFailure(
        cells: List<Pair<Int, Int>>,
        stepIndex: Long,
        includeHalo: Boolean,
    ) {
        for ((c, r) in cells) {
            val primaryKey = AiPlacementAdvisor.packCell(c, r)
            val fails = (siteFailureCounts[primaryKey] ?: 0) + 1
            siteFailureCounts[primaryKey] = fails
            val cooldownSteps = SITE_BASE_COOLDOWN_STEPS * (1L shl min(3, fails - 1))
            val until = stepIndex + cooldownSteps
            siteCooldownUntilStep[primaryKey] = max(siteCooldownUntilStep[primaryKey] ?: 0L, until)
            if (includeHalo) {
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val hk = AiPlacementAdvisor.packCell(c + dx, r + dy)
                        siteCooldownUntilStep[hk] = max(siteCooldownUntilStep[hk] ?: 0L, stepIndex + SITE_BASE_COOLDOWN_STEPS)
                    }
                }
            }
        }
    }

    companion object {
        private const val DOMAIN_REFRESH_INTERVAL_STEPS: Long = 180L
        private const val SITE_BASE_COOLDOWN_STEPS: Long = 240L
        private const val STALLED_BUILD_WALK_TIMEOUT_STEPS: Long = 360L
        private const val STALLED_BUILD_MIN_PROGRESS_WORLD: Double = 8.0
    }
}
