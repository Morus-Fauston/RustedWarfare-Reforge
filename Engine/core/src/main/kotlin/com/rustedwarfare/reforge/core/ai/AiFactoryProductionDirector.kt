package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CancelProductionAction
import com.rustedwarfare.reforge.core.sim.FactoryQueueObservation
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.UnitAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Deep module owning factory rally-point strategy, savings reservations, P0 zero-builder recovery,
 * and domain-weighted combat unit production across completed factories (`ENG-P024-002` / `ADR-020`).
 */
internal class AiFactoryProductionDirector(
    val placementAdvisor: AiPlacementAdvisor = AiPlacementAdvisor(),
    private val reachability: AiReachabilityAndGeometry = AiReachabilityAndGeometry(),
    private val nonceSequence: AiNonceSequence = AiNonceSequence(),
) {
    private data class HeldProductReservation(
        val unitId: String,
        val reservedAtStep: Long,
    )

    private val lastRallyFrontTargetByFactory = HashMap<String, Position?>()
    private var factoryTurnCursor: Int = 0
    private val reservedNextProductByFactoryId = HashMap<String, HeldProductReservation>()
    private val fallbackUnitPartition = AiStepUnitPartition()

    internal fun nextHex32Nonce(context: AiMatchContext, stepIndex: Long): String =
        nonceSequence.nextHex32Nonce(context, stepIndex)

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
        resolveDomainProfile: (AiMatchContext, AiRosterIndex, PlayerObservation, Position, Collection<Position>) -> AiDomainProfile,
    ): AiStepExecutionContext? {
        val defs = context.unitDefinitions
        val partition = unitPartition ?: fallbackUnitPartition.also { it.populate(context, roster, observation) }
        val ownCompletedFactories = partition.ownCompletedFactories
        val ownCompletedCommandBases = partition.ownCompletedCommandBases
        val liveBuilderCount = partition.ownBuilders.size
        if (ownCompletedFactories.isEmpty() && ownCompletedCommandBases.isEmpty()) {
            return budgetOverride?.let { AiStepExecutionContext(budget = it, unitPartition = partition) }
        }
        val liveProducerIds = HashSet<String>(ownCompletedFactories.size + ownCompletedCommandBases.size)
        for (f in ownCompletedFactories) liveProducerIds += f.unitId
        for (c in ownCompletedCommandBases) liveProducerIds += c.unitId
        reservedNextProductByFactoryId.keys.retainAll(liveProducerIds)
        lastRallyFrontTargetByFactory.keys.retainAll(liveProducerIds)

        val budget = budgetOverride ?: AiEconomyBudget.evaluate(context, roster, profile, observation)
        val homeAnchor = reachability.resolveHomeAnchor(context, roster, partition)
        val domainProfile = domainOverride ?: resolveDomainProfile(
            context,
            roster,
            observation,
            homeAnchor,
            hints.activeRememberedHostileBuildingPositions(context, observation),
        )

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
                return AiStepExecutionContext(budget = budget, freezeNonEmergencySpend = true, unitPartition = partition)
            }
        }

        // 2. Domain-weighted combat unit production across completed factories
        // Reserve savings window when an un-upgraded extractor is ready to step up (`T1 -> T2`) or when a
        // pure cross-sea theatre still needs its first SEA/AIR factory (`ENG-P025-009`), so frequent 1.5s
        // unit production cannot perpetually drain cash below `factoryPrice + emergencyReserveCredits`.
        val extractorUpgradeSavingFloor: Double = computeExtractorUpgradeSavingFloor(
            context = context,
            roster = roster,
            profile = profile,
            observation = observation,
            budget = budget,
            forBuildingExpansion = false,
            plannedOrLiveExtractorCount = 0,
        )
        val crossSeaFactorySavingFloor: Double = computeCrossSeaFactorySavingFloor(
            context = context,
            roster = roster,
            profile = profile,
            domainProfile = domainProfile,
            observation = observation,
            budget = budget,
            homeAnchor = homeAnchor,
            liveBuilderCount = liveBuilderCount,
        )
        val productionSavingFloor: Double = max(extractorUpgradeSavingFloor, crossSeaFactorySavingFloor)
        val maxQueueDepth = when {
            budget.isHighFundsSurplus -> profile.highFundsFactoryQueueDepth
            budget.unreservedCredits >= 2_600.0 -> profile.maxFactoryQueueDepth
            else -> 1
        }
        val readyFactories = ownCompletedFactories
            .filter { fac ->
                if (fac.unitId in upgradingIds) return@filter false
                val curDepth = roster.factoryEntry(fac.typeId)?.upgradeDepth ?: 0
                val wantsUpgrade = !budget.isHighFundsSurplus &&
                    profile.maxFactoryUpgradeDepth > curDepth &&
                    selectBestForwardUpgrade(roster, fac.typeId, profile.maxTechTier) != null
                // Keep queue depth at 1 on factories still awaiting P4 T2 upgrade so `fq.items.size > 1` never blocks T2!
                val allowedDepth = if (wantsUpgrade) 1 else maxQueueDepth
                (factoryQueuesById[fac.unitId]?.items?.size ?: 0) < allowedDepth
            }
            .sortedBy { it.unitId }
        if (readyFactories.isEmpty()) return AiStepExecutionContext(budget = budget, unitPartition = partition)

        var ownLiveCombatCount = 0
        var ownLongRangeSiegeCount = 0
        var ownNavalCombatCount = 0
        var ownAirCombatCount = 0
        val ownAlive = partition.ownAlive
        for (i in 0 until ownAlive.size) {
            val u = ownAlive[i]
            val e = roster.combatEntry(u.typeId) ?: continue
            if (isMainlineCombatEntry(roster, e)) {
                ownLiveCombatCount += 1
                if (e.domain == AiCombatDomain.NAVAL) {
                    ownNavalCombatCount += 1
                } else if (e.domain == AiCombatDomain.AIR) {
                    ownAirCombatCount += 1
                }
                if (e.introspection.effectiveMaxAttackRange >= 245.0) {
                    ownLongRangeSiegeCount += 1
                }
            }
        }
        val hasCompletedAirFactory = ownCompletedFactories.any { fac ->
            roster.factoryEntry(fac.typeId)?.category == AiFactoryCategory.AIR
        }
        val hasCompletedUpgradedAirFactory = ownCompletedFactories.any { f ->
            val r = roster.factoryEntry(f.typeId)
            r?.category == AiFactoryCategory.AIR && ((r.upgradeDepth > 0) || r.tier.level >= 2)
        }
        var activeProducingFactoryCount = observation.factoryQueues.count { it.items.isNotEmpty() }
        // Sort upgraded T2+ factories ahead of T1 factories when idle, and rotate within each tier so $350 T1 spam
        // never starves idle T2+ factories (`landFactoryT2`, `airFactoryT2`, `seaFactoryT2`) of cash for heavy T2 units!
        val startIdx = Math.floorMod(factoryTurnCursor, readyFactories.size)
        val cursorRotated = List(readyFactories.size) { offset ->
            readyFactories[(startIdx + offset) % readyFactories.size]
        }
        val rotatedFactories = cursorRotated.sortedByDescending { fac ->
            val role = roster.factoryEntry(fac.typeId)
            val tierScore = if ((role?.upgradeDepth ?: 0) > 0 || (role?.tier?.level ?: 1) >= 2) 2 else 0
            // On cross-sea maps, once naval supremacy (>= 4 ships) is established, prioritize AIR factories to hit inland bases;
            // conversely, once air force (>= 5 aircraft) is established while naval force is depleted (< 2 ships), boost SEA
            // factories so enemy submarines never stalemate an air-heavy fleet.
            val crossSeaAirBoost = if (!domainProfile.hasLandRouteToAnyEnemySpawn && ownNavalCombatCount >= 4 &&
                role?.category == AiFactoryCategory.AIR
            ) 4 else 0
            val crossSeaNavalRecoveryBoost = if (!domainProfile.hasLandRouteToAnyEnemySpawn && ownAirCombatCount >= 5 &&
                ownNavalCombatCount < 2 && role?.category == AiFactoryCategory.SEA
            ) 4 else 0
            tierScore + crossSeaAirBoost + crossSeaNavalRecoveryBoost
        }

        val anyCompletedUpgradedFactory = ownCompletedFactories.any { fac ->
            val r = roster.factoryEntry(fac.typeId)
            (r?.upgradeDepth ?: 0) > 0 || (r?.tier?.level ?: 1) >= 2
        }
        var stalledSavingForUpgradedUnit = false

        for ((turnIdx, fac) in rotatedFactories.withIndex()) {
            val fDef = defs[fac.typeId] ?: continue
            val facRole = roster.factoryEntry(fac.typeId)
            // On cross-sea island maps, cap redundant naval fleet spam once >= 6 warships exist and an airFactory is ready
            // so funds flow into aircraft capable of destroying inland enemy Command Centers!
            if (!domainProfile.hasLandRouteToAnyEnemySpawn &&
                facRole?.category == AiFactoryCategory.SEA &&
                hasCompletedAirFactory &&
                ownNavalCombatCount >= 6 &&
                !budget.isHighFundsSurplus
            ) {
                continue
            }
            val isUpgradedFactory = (facRole?.upgradeDepth ?: 0) > 0 || (facRole?.tier?.level ?: 1) >= 2
            val curQueueSize = factoryQueuesById[fac.unitId]?.items?.size ?: 0
            if (!isUpgradedFactory && stalledSavingForUpgradedUnit && !budget.isHighFundsSurplus) {
                continue
            }
            // Once a T2+ factory is online and we already field >= 4 combat units, keep upgradeable T1 factories
            // from draining cash below $2,100 on short-range T1 fodder so T2+ factories & P4 T2 upgrades stay funded —
            // EXCEPT never starve a newly completed T1 SEA factory before opening naval presence (`ownNavalCombatCount < 3`)
            // while no upgraded AIR factory is already carrying the cross-sea air assault!
            val isOpeningMaritimeDomainFactory =
                facRole?.category == AiFactoryCategory.SEA && (
                    (ownNavalCombatCount < 3 && !hasCompletedUpgradedAirFactory) ||
                        (!domainProfile.hasLandRouteToAnyEnemySpawn && ownAirCombatCount >= 5 && ownNavalCombatCount < 2)
                    )
            val canThisFactoryUpgrade = selectBestForwardUpgrade(roster, fac.typeId, profile.maxTechTier) != null
            if (!isUpgradedFactory && !isOpeningMaritimeDomainFactory && canThisFactoryUpgrade &&
                anyCompletedUpgradedFactory && ownLiveCombatCount >= 4 &&
                !budget.isHighFundsSurplus && budget.unreservedCredits < 2_100.0
            ) {
                continue
            }
            val toQueueCount = if (budget.isHighFundsSurplus) min(2, maxQueueDepth - curQueueSize) else 1

            for (slot in 0 until toQueueCount) {
                val isFirstEmpireSlot = activeProducingFactoryCount == 0 && (curQueueSize + slot) == 0 && turnIdx == 0
                val desired = selectOrHoldDesiredCombatProduct(
                    context = context,
                    roster = roster,
                    profile = profile,
                    domainProfile = domainProfile,
                    observation = observation,
                    factoryId = fac.unitId,
                    factoryDef = fDef,
                    budget = budget,
                    hints = hints,
                )
                if (desired == null) {
                    if (turnIdx == 0) {
                        factoryTurnCursor = (startIdx + 1) % max(1, readyFactories.size)
                    }
                    break
                }

                if (productionSavingFloor > 0.0 &&
                    budget.unreservedCredits - desired.introspection.cost.toDouble() < productionSavingFloor
                ) {
                    if (isUpgradedFactory) stalledSavingForUpgradedUnit = true
                    break
                }

                var chosenProduct: AiCombatUnitEntry = desired
                var burn = AiEconomyBudget.estimateProductionBurnPerSec(
                    chosenProduct.definition,
                    fDef.production?.speedMultiplier ?: 1f,
                )
                var priority = if (chosenProduct.tier == AiUnitTier.EXPERIMENTAL) {
                    AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC
                } else {
                    AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION
                }
                if (!budget.canAuthorize(chosenProduct.introspection.cost, burn, priority, isFirstEmpireSlot)) {
                    // Hold cash across steps for naval capital ships, T2+ units, or base-cracking long-range siege (`>= 245px`) once army >= 4!
                    val worthSavingAcrossSteps = chosenProduct.domain == AiCombatDomain.NAVAL ||
                        chosenProduct.tier.level >= 2 ||
                        (chosenProduct.introspection.effectiveMaxAttackRange >= 245.0 && ownLiveCombatCount >= 4 && ownLongRangeSiegeCount < 3)
                    if (!worthSavingAcrossSteps) {
                        reservedNextProductByFactoryId.remove(fac.unitId)
                        val affordableFallback = fDef.production?.unitTypeIds.orEmpty()
                            .mapNotNull { pid -> roster.combatEntry(pid) }
                            .filter { e ->
                                isMainlineCombatEntry(roster, e) &&
                                    e.tier.level <= profile.maxTechTier.level &&
                                    e.introspection.cost <= profile.maxCombatUnitCost &&
                                    (domainProfile.allowOffensiveLandProduction || e.domain != AiCombatDomain.LAND) &&
                                    !(e.canAttackAir && !e.canAttackLand && !e.canAttackUnderwater) &&
                                    !(e.domain == AiCombatDomain.AIR && e.tier == AiUnitTier.T1 && e.introspection.maxHp <= 130.0 && roster.factoryEntry(fDef.id)?.category != AiFactoryCategory.AIR) &&
                                    budget.canAuthorize(
                                        e.introspection.cost,
                                        AiEconomyBudget.estimateProductionBurnPerSec(e.definition, fDef.production?.speedMultiplier ?: 1f),
                                        AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION,
                                        isFirstEmpireSlot,
                                    )
                            }
                            .maxByOrNull { it.costEfficiencyScore }
                        if (affordableFallback != null) {
                            chosenProduct = affordableFallback
                            burn = AiEconomyBudget.estimateProductionBurnPerSec(
                                chosenProduct.definition,
                                fDef.production?.speedMultiplier ?: 1f,
                            )
                            priority = AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION
                        } else {
                            break
                        }
                    } else {
                        if ((turnIdx == 0 || (isUpgradedFactory && curQueueSize == 0)) &&
                            chosenProduct.introspection.cost <= 2_600L
                        ) {
                            stalledSavingForUpgradedUnit = true
                        }
                        if (turnIdx == 0 && budget.unreservedCredits < chosenProduct.introspection.cost * 0.75) {
                            factoryTurnCursor = (startIdx + 1) % max(1, readyFactories.size)
                        }
                        break
                    }
                }

                val res = sink.submit(
                    ProduceAction(
                        actionId = sink.nextActionId("ai-prod"),
                        actorPlayerId = context.playerId,
                        unitId = fac.unitId,
                        productionTypeId = chosenProduct.unitId,
                        unitNonce = nextHex32Nonce(context, observation.stepIndex),
                        world = sink.world,
                    ),
                )
                if (res is ActionResult.Accepted) {
                    reservedNextProductByFactoryId.remove(fac.unitId)
                    budget.recordImmediateSpend(chosenProduct.introspection.cost, burn)
                    if (curQueueSize + slot == 0) activeProducingFactoryCount += 1
                    if (turnIdx == 0) {
                        factoryTurnCursor = (startIdx + 1) % max(1, readyFactories.size)
                    }
                } else {
                    reservedNextProductByFactoryId.remove(fac.unitId)
                    break
                }
            }
        }
        return AiStepExecutionContext(budget = budget, unitPartition = partition)
    }

    fun configureSafeFactoryRallies(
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

    data class P0BuilderGuardResult(
        val totalLiveOrQueuedBuilders: Int,
        val freezeNonEmergencySpend: Boolean,
    )

    fun ensureEmergencyBuilderOrFreezeSpend(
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
        val builderTypeIds = roster.builderTypeIds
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


    fun selectOrHoldDesiredCombatProduct(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        domainProfile: AiDomainProfile,
        observation: PlayerObservation,
        factoryId: String,
        factoryDef: UnitDefinition,
        budget: AiEconomyBudget,
        hints: AiTacticalProductionHints,
    ): AiCombatUnitEntry? {
        val prodIds = factoryDef.production?.unitTypeIds ?: return null
        var ownPureAaCount = 0
        var ownFragileT1AirCount = 0
        var ownHasNonAirFactory = false
        for (u in observation.units) {
            if (!u.alive || u.ownerPlayerId != context.playerId) continue
            val fRole = roster.factoryEntry(u.typeId)
            if (fRole != null && fRole.category != AiFactoryCategory.AIR && u.constructionProgress >= 1f) {
                ownHasNonAirFactory = true
            }
            val e = roster.combatEntry(u.typeId) ?: continue
            if (e.canAttackAir && !e.canAttackLand && !e.canAttackUnderwater) {
                ownPureAaCount += 1
            }
            if (e.domain == AiCombatDomain.AIR && e.tier == AiUnitTier.T1 && e.introspection.maxHp <= 130.0) {
                ownFragileT1AirCount += 1
            }
        }
        for (fq in observation.factoryQueues) {
            for (item in fq.items) {
                val e = roster.combatEntry(item.typeId) ?: continue
                if (e.domain == AiCombatDomain.AIR && e.tier == AiUnitTier.T1 && e.introspection.maxHp <= 130.0) {
                    ownFragileT1AirCount += 1
                }
            }
        }
        val allowPureAntiAirSpecialist = hints.enemyAirThreatWeight >= 0.22 && ownPureAaCount < 2
        val factoryCanUpgradeToHigherAir = profile.maxTechTier.level >= AiUnitTier.T2.level &&
            roster.forwardUpgradesFrom(factoryDef.id).isNotEmpty()
        val capFragileT1Air = ownHasNonAirFactory || factoryCanUpgradeToHigherAir
        val allowFragileT1Air = !capFragileT1Air || ownFragileT1AirCount < 3

        val maxReasonableCost = if (budget.isInfiniteBypass || budget.isHighFundsSurplus) {
            profile.maxCombatUnitCost
        } else {
            min(
                profile.maxCombatUnitCost,
                max(2_200L, (budget.grossIncomePerSecond * 45.0 + budget.unreservedCredits).toLong()),
            )
        }

        val held = reservedNextProductByFactoryId[factoryId]
        if (held != null && held.unitId in prodIds) {
            val heldEntry = roster.combatEntry(held.unitId)
            val isPureAa = heldEntry != null && heldEntry.canAttackAir && !heldEntry.canAttackLand && !heldEntry.canAttackUnderwater
            val isFragileT1Air = heldEntry != null &&
                heldEntry.domain == AiCombatDomain.AIR && heldEntry.tier == AiUnitTier.T1 && heldEntry.introspection.maxHp <= 130.0
            val heldTooLongUnaffordable = (observation.stepIndex - held.reservedAtStep) > 2_100L &&
                heldEntry != null && budget.unreservedCredits < heldEntry.introspection.cost.toDouble()
            if (heldEntry != null &&
                !heldTooLongUnaffordable &&
                heldEntry.introspection.cost <= maxReasonableCost &&
                isMainlineCombatEntry(roster, heldEntry) &&
                (!isPureAa || allowPureAntiAirSpecialist) &&
                (!isFragileT1Air || allowFragileT1Air) &&
                heldEntry.tier.level <= profile.maxTechTier.level &&
                (domainProfile.allowOffensiveLandProduction || heldEntry.domain != AiCombatDomain.LAND)
            ) {
                return heldEntry
            }
            reservedNextProductByFactoryId.remove(factoryId)
        }

        val scored = ArrayList<Pair<AiCombatUnitEntry, Double>>(prodIds.size)
        var totalWeight = 0.0

        for (pid in prodIds) {
            val entry = roster.combatEntry(pid) ?: continue
            if (!isMainlineCombatEntry(roster, entry)) continue
            if (entry.tier.level > profile.maxTechTier.level) continue
            if (entry.tier == AiUnitTier.EXPERIMENTAL && !profile.allowExperimentalUnits) continue
            if (!domainProfile.allowOffensiveLandProduction && entry.domain == AiCombatDomain.LAND) continue
            if (entry.introspection.cost > maxReasonableCost) continue
            // Never stall an early/mid-game factory for 60s+ saving up for an unaffordable super-unit
            // (`>= $2,600`, or `>= $1,800` on an un-upgraded T1 factory like `amphibiousJet`) when cash is still far short;
            // only roll expensive units once affordable (>=80% cash) or high-funds!
            val isUnupgradedLuxury = (roster.factoryEntry(factoryDef.id)?.upgradeDepth ?: 0) == 0 &&
                entry.introspection.cost >= 1_800L
            if ((entry.tier.level >= AiUnitTier.T3.level || entry.introspection.cost >= 2_600L || isUnupgradedLuxury) &&
                !budget.isInfiniteBypass &&
                !budget.isHighFundsSurplus &&
                budget.unreservedCredits < entry.introspection.cost * 0.80
            ) continue

            val isPureAntiAir = entry.canAttackAir && !entry.canAttackLand && !entry.canAttackUnderwater
            if (isPureAntiAir && !allowPureAntiAirSpecialist) continue
            val isFragileT1Air = entry.domain == AiCombatDomain.AIR &&
                entry.tier == AiUnitTier.T1 && entry.introspection.maxHp <= 130.0
            if (isFragileT1Air && !allowFragileT1Air) continue

            val domWeight = domainProfile.weightFor(entry.domain)
            if (domWeight <= 0.0 && entry.domain != AiCombatDomain.AMPHIBIOUS && entry.domain != AiCombatDomain.AIR) {
                continue
            }

            var weight = max(0.15, domWeight) * max(0.1, entry.costEfficiencyScore)
            if (entry.introspection.fogOfWarSightRange >= 20 && entry.costEfficiencyScore < 0.65) {
                // De-emphasize high-vision low-combat-efficiency recon units in mainline army production
                weight *= 0.22
            }
            if (entry.introspection.effectiveMinAttackRange > 35.0) {
                val ownSiegeDeficit = observation.units.count { u ->
                    u.alive && u.ownerPlayerId == context.playerId &&
                        (roster.combatEntry(u.typeId)?.introspection?.effectiveMaxAttackRange ?: 0.0) >= 245.0
                } < 3 && observation.units.count { u ->
                    u.alive && u.ownerPlayerId == context.playerId &&
                        roster.combatEntry(u.typeId)?.let { isMainlineCombatEntry(roster, it) } == true
                } >= 4
                weight *= if (ownSiegeDeficit && entry.introspection.effectiveMaxAttackRange >= 245.0) 1.55 else 0.42
            }
            if (entry.domain == AiCombatDomain.NAVAL &&
                entry.introspection.maxHp <= 180.0 &&
                entry.introspection.effectiveMaxAttackRange <= 125.0
            ) {
                // De-emphasize short-range light patrol boats/probes in favor of fleet warships & attack submarines
                weight *= 0.18
            }
            if (isPureAntiAir) {
                weight *= 0.45
            }
            if (entry.tier.level >= 2) {
                val facDepth = roster.factoryEntry(factoryDef.id)?.upgradeDepth ?: 0
                val upgradeMult = if (facDepth > 0) 5.5 else 2.6
                weight *= (1.0 + (entry.tier.level - 1) * upgradeMult)
            } else if ((roster.factoryEntry(factoryDef.id)?.upgradeDepth ?: 0) > 0 &&
                entry.introspection.effectiveMaxAttackRange < 245.0
            ) {
                // Upgraded T2+ factories strongly prefer T2+ heavy armor/gunships & long-range siege over T1 filler!
                weight *= 0.18
            }
            if (profile.enableThreatAntiAirBoost && hints.enemyAirThreatWeight > 0.15 && entry.canAttackAir) {
                weight *= (1.0 + hints.enemyAirThreatWeight * 2.2)
            }
            if (hints.enemySubThreatWeight > 0.15) {
                if (entry.canAttackUnderwater) {
                    weight *= (1.0 + hints.enemySubThreatWeight * 1.4)
                } else if (entry.domain == AiCombatDomain.NAVAL) {
                    weight *= 0.72
                }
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
        val chosen = if (scored.size == 1) {
            scored.first().first
        } else {
            var roll = context.random.nextDouble() * totalWeight
            var picked = scored.last().first
            for ((entry, w) in scored) {
                roll -= w
                if (roll <= 0.0) {
                    picked = entry
                    break
                }
            }
            picked
        }
        reservedNextProductByFactoryId[factoryId] = HeldProductReservation(chosen.unitId, observation.stepIndex)
        return chosen
    }

    /**
     * Protects cash accumulation for the first SEA and AIR factories in an [AiTheatreConnectivity.ALL_CROSS_SEA]
     * theatre (`ENG-P025-009`), preventing medium-cadence unit production (e.g. `$450` hovertanks or ships every 1.5s)
     * from perpetually draining cash below `factoryPrice + emergencyReserveCredits` on EASY/NORMAL economies.
     */
    private fun computeCrossSeaFactorySavingFloor(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        domainProfile: AiDomainProfile,
        observation: PlayerObservation,
        budget: AiEconomyBudget,
        homeAnchor: Position,
        liveBuilderCount: Int,
    ): Double {
        if (budget.isInfiniteBypass || budget.isHighFundsSurplus || liveBuilderCount <= 0) return 0.0
        if (domainProfile.theatreConnectivity != AiTheatreConnectivity.ALL_CROSS_SEA) return 0.0

        var hasSea = false
        var hasAir = false
        var hasLandOrMech = false
        var ownCombatCount = 0
        for (u in observation.units) {
            if (!u.alive || u.ownerPlayerId != context.playerId) continue
            when (roster.factoryEntry(u.typeId)?.category) {
                AiFactoryCategory.SEA -> hasSea = true
                AiFactoryCategory.AIR -> hasAir = true
                AiFactoryCategory.LAND, AiFactoryCategory.MECH_OR_SPECIAL -> hasLandOrMech = true
                else -> Unit
            }
            for (t in u.tasks) {
                val bType = t.buildingTypeId ?: continue
                when (roster.factoryEntry(bType)?.category) {
                    AiFactoryCategory.SEA -> hasSea = true
                    AiFactoryCategory.AIR -> hasAir = true
                    AiFactoryCategory.LAND, AiFactoryCategory.MECH_OR_SPECIAL -> hasLandOrMech = true
                    else -> Unit
                }
            }
            if (roster.combatEntry(u.typeId)?.let { isMainlineCombatEntry(roster, it) } == true) {
                ownCombatCount += 1
            }
        }
        for (bp in observation.constructionBlueprints) {
            if (bp.ownerPlayerId != context.playerId) continue
            when (roster.factoryEntry(bp.desiredTypeId)?.category) {
                AiFactoryCategory.SEA -> hasSea = true
                AiFactoryCategory.AIR -> hasAir = true
                AiFactoryCategory.LAND, AiFactoryCategory.MECH_OR_SPECIAL -> hasLandOrMech = true
                else -> Unit
            }
        }

        // Never freeze unit production while a hostile force is actively attacking our home base.
        for (u in observation.units) {
            if (!u.alive || !context.isHostile(u.ownerPlayerId)) continue
            val dx = u.position.x - homeAnchor.x
            val dy = u.position.y - homeAnchor.y
            if (dx * dx + dy * dy <= 420.0 * 420.0) {
                return 0.0
            }
        }

        // 1. Pre-discovery LAND/MECH factory draining cash before we own ANY cross-sea factory (SEA or AIR):
        // protect cash accumulation for the first SEA factory.
        val rootSea = if (domainProfile.allowSeaFactory && !hasSea && !hasAir && hasLandOrMech) {
            roster.rootFactoriesForCategory(AiFactoryCategory.SEA).firstOrNull()
        } else null
        if (rootSea != null && ownCombatCount >= 2) {
            return AiEconomyBudget.sitePriceOf(rootSea.definition).toDouble() + profile.emergencyReserveCredits + 60.0
        }

        // 2. Unlocking the first AIR factory when slow-cadence EASY (`targetBaseFactories <= 1`) or a
        // pre-discovery LAND/MECH transition (`hasLandOrMech`) would otherwise drain cash below `airFactory` price.
        // Standard NORMAL/HARD island openings (`!hasLandOrMech && targetBaseFactories >= 2`) naturally fund
        // `airFactory` without freezing their `seaFactory`.
        val rootAir = if (!hasAir && (hasSea || !domainProfile.allowSeaFactory) &&
            (profile.targetBaseFactories <= 1 || hasLandOrMech)
        ) {
            roster.rootFactoriesForCategory(AiFactoryCategory.AIR).firstOrNull()
        } else null
        if (rootAir != null && ownCombatCount >= 4) {
            return AiEconomyBudget.sitePriceOf(rootAir.definition).toDouble() + profile.emergencyReserveCredits + 60.0
        }
        return 0.0
    }

    fun computeExtractorUpgradeSavingFloor(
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
            } else if (roster.combatEntry(u.typeId)?.let { isMainlineCombatEntry(roster, it) } == true) {
                ownCombatCount += 1
            }
        }
        if (minNextUpgradePrice == null && forBuildingExpansion) {
            val rootId = roster.rootExtractors.firstOrNull()?.unitId
            if (rootId != null) {
                minNextUpgradePrice = selectBestForwardUpgrade(roster, rootId, profile.maxTechTier)?.price
            }
        }
        if (!hasActiveExtractorUpgrade && minNextUpgradePrice != null && upgradedExtractorCount == 0) {
            val targetThreshold = minNextUpgradePrice.toDouble() + profile.emergencyReserveCredits * 0.50
            if (forBuildingExpansion) {
                val effectiveExtractors = max(liveExtractorCount, plannedOrLiveExtractorCount)
                return if (effectiveExtractors >= 2) targetThreshold else 0.0
            }
            if (completedExtractorCount >= 2) {
                val queuedCombat = observation.factoryQueues.sumOf { it.items.size }
                if (ownCombatCount + queuedCombat >= 3) {
                    return targetThreshold
                }
            }
        }

        // Once field army is solid (`>= 5` live combat units) and `>= 2` factories exist, hold briefly for 1st T2 factory upgrade
        // (strictly respecting `maxFactoryUpgradeDepth`, `maxUpgradedFactories`, and `maxCombatUnitCost` so production never saves for a disallowed upgrade)!
        if (!forBuildingExpansion &&
            ownCombatCount >= 5 &&
            profile.maxTechTier.level >= AiUnitTier.T2.level &&
            profile.maxFactoryUpgradeDepth > 0 &&
            profile.maxUpgradedFactories > 0
        ) {
            val defs = context.unitDefinitions
            var upgradedOrUpgradingFacCount = 0
            var anyFactoryCurrentlyUpgrading = false
            var completedFacs = 0
            var minFacUpgPrice: Long? = null
            var minAirFacUpgPrice: Long? = null
            for (u in observation.units) {
                if (!u.alive || u.ownerPlayerId != context.playerId) continue
                val fEntry = roster.factoryEntry(u.typeId) ?: continue
                if (u.unitId in upgradingIds) {
                    upgradedOrUpgradingFacCount += 1
                    anyFactoryCurrentlyUpgrading = true
                } else if (fEntry.upgradeDepth > 0) {
                    upgradedOrUpgradingFacCount += 1
                    completedFacs += 1
                } else if (u.constructionProgress >= 1f) {
                    completedFacs += 1
                    val fEdge = selectBestForwardUpgrade(roster, u.typeId, profile.maxTechTier)
                    if (fEdge != null) {
                        val currentProdIds = defs[u.typeId]?.production?.unitTypeIds.orEmpty().toSet()
                        val upgradedProdIds = defs[fEdge.targetTypeId]?.production?.unitTypeIds.orEmpty()
                        val minUnlockedCost = upgradedProdIds
                            .filter { it !in currentProdIds }
                            .mapNotNull { pid -> roster.combatEntry(pid)?.introspection?.cost }
                            .filter { it <= profile.maxCombatUnitCost }
                            .minOrNull()
                        val unlocksReadyUnit = minUnlockedCost != null &&
                            (minUnlockedCost < 4_000L || ownCombatCount >= 10)
                        if (unlocksReadyUnit) {
                            if (minFacUpgPrice == null || fEdge.price < minFacUpgPrice) {
                                minFacUpgPrice = fEdge.price
                            }
                            if (fEntry.category == AiFactoryCategory.AIR && (minAirFacUpgPrice == null || fEdge.price < minAirFacUpgPrice)) {
                                minAirFacUpgPrice = fEdge.price
                            }
                        }
                    }
                }
            }
            if (upgradedOrUpgradingFacCount == 0 && completedFacs >= 2 && minFacUpgPrice != null) {
                return minFacUpgPrice.toDouble() + profile.emergencyReserveCredits * 1.25
            }
            if (!anyFactoryCurrentlyUpgrading &&
                upgradedOrUpgradingFacCount < profile.maxUpgradedFactories &&
                minAirFacUpgPrice != null &&
                ownCombatCount >= 7
            ) {
                return minAirFacUpgPrice.toDouble() + profile.emergencyReserveCredits * 1.25
            }
        }
        return 0.0
    }

    fun selectBestForwardUpgrade(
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


    companion object {
        private const val HELD_PRODUCT_RESERVATION_MAX_STEPS: Long = 600L
    }
}
