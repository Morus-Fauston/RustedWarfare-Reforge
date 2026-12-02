package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.max

/**
 * Priority bands for [AiEconomyBudget] spend authorization (`SPEC §3.2` / `ENG-P022-003`).
 */
enum class AiSpendPriority(val rank: Int) {
    /** `P0`: Emergency 0-builder recovery — bypasses reserve & burn-rate ceilings whenever upfront cost is met. */
    P0_EMERGENCY_BUILDER(0),

    /** `P1`: Resource-pool extractor claim — reserves full site cost in transit, exempt from burn-rate throttle. */
    P1_RESOURCE_EXTRACTOR(1),

    /** `P2`: Extractor upgrades, passive generators, and secondary builders. */
    P2_ECONOMY_UPGRADE(2),

    /** `P3`: Core domain factories, defense/AA turrets, repair bays, and baseline unit production. */
    P3_CORE_INFRA_AND_PRODUCTION(3),

    /** `P4`: T2/T3 factory upgrades, experimental production lines, strategic ordnance & optional modules. */
    P4_HIGH_TECH_AND_STRATEGIC(4),
}

/**
 * Mutable intra-step streaming economy & anti-stall safety valve (`ENG-P022-003` §1 / `SPEC §3.2.1`).
 *
 * Combines two complementary protections tailored to `RustedWarfare-Reforge` economy rules:
 * 1. **In-transit uncommitted build reservation (`reservedInTransitBuildCredits`)**:
 *    Because `BuildAction` charges credits upon builder arrival at the foundation rather than at command
 *    submission, any active `UnitTaskKind.BUILD` task reserves its full construction price upfront so
 *    factory `ProduceAction` or `UpgradeAction` orders never starve an en-route builder into an
 *    `insufficient-funds` stall deadlock.
 * 2. **Streaming burn-rate + excess cash buffer window (`allowedBurnPerSecond`)**:
 *    Balances ongoing construction/production/upgrade burn against passive income plus an excess-cash
 *    spend window (`(unreservedCredits - emergencyReserve) / excessBufferWindowSeconds`), preventing
 *    stalls in standard `$4,000` starts while rapidly ramping multi-line production in `$50,000` high-funds
 *    matches and bypassing ceilings completely under `INFINITE` sandbox funds.
 */
class AiEconomyBudget private constructor(
    val currentCredits: Double,
    val hasFiniteCredits: Boolean,
    val isInfiniteBypass: Boolean,
    val grossIncomePerSecond: Double,
    val emergencyReserveCredits: Double,
    val bufferWindowSeconds: Double,
    initialReservedInTransitCredits: Double,
    initialActiveBurnPerSecond: Double,
) {
    var reservedInTransitCredits: Double = initialReservedInTransitCredits
        private set

    var committedImmediateSpendThisStep: Double = 0.0
        private set

    var activeBurnPerSecond: Double = initialActiveBurnPerSecond
        private set

    val unreservedCredits: Double
        get() = if (!hasFiniteCredits) Double.MAX_VALUE
        else max(0.0, currentCredits - committedImmediateSpendThisStep - reservedInTransitCredits)

    val isHighFundsSurplus: Boolean
        get() = isInfiniteBypass || unreservedCredits >= HIGH_FUNDS_SURPLUS_THRESHOLD

    val bufferSpendPerSecond: Double
        get() {
            if (isInfiniteBypass) return Double.POSITIVE_INFINITY
            val excess = max(0.0, unreservedCredits - emergencyReserveCredits)
            return excess / max(1.0, bufferWindowSeconds)
        }

    val allowedBurnPerSecond: Double
        get() = if (isInfiniteBypass) Double.POSITIVE_INFINITY
        else max(MIN_BASELINE_BURN_PER_SECOND, grossIncomePerSecond * 1.15 + bufferSpendPerSecond)

    /**
     * Evaluates whether a spend of [upfrontOrSitePrice] with streaming rate [candidateBurnPerSecond]
     * is safe under [priority].
     */
    fun canAuthorize(
        upfrontOrSitePrice: Long,
        candidateBurnPerSecond: Double,
        priority: AiSpendPriority,
        isFirstEmpireProductionSlot: Boolean = false,
    ): Boolean {
        val price = max(0L, upfrontOrSitePrice).toDouble()
        if (isInfiniteBypass) {
            if (!hasFiniteCredits) return true
            val finiteAvailable = if (priority == AiSpendPriority.P0_EMERGENCY_BUILDER) {
                currentCredits - committedImmediateSpendThisStep
            } else {
                unreservedCredits
            }
            return finiteAvailable >= price
        }

        if (priority == AiSpendPriority.P0_EMERGENCY_BUILDER) {
            return (currentCredits - committedImmediateSpendThisStep) >= price
        }

        val available = unreservedCredits
        if (available < price) return false

        if (priority == AiSpendPriority.P1_RESOURCE_EXTRACTOR) {
            return true
        }

        val requiredPostSpendReserve = when (priority) {
            AiSpendPriority.P2_ECONOMY_UPGRADE -> emergencyReserveCredits * 0.50
            AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION -> emergencyReserveCredits
            AiSpendPriority.P4_HIGH_TECH_AND_STRATEGIC -> emergencyReserveCredits * 1.20
            AiSpendPriority.P0_EMERGENCY_BUILDER, AiSpendPriority.P1_RESOURCE_EXTRACTOR -> 0.0
        }
        if (available - price < requiredPostSpendReserve) {
            return false
        }

        // Economy upgrades (`P2`) and the lead production slot when zero factories are currently producing
        // pay 100% upfront after subtracting all in-transit builder reservations, ensuring factories never sit all-empty.
        if (priority == AiSpendPriority.P2_ECONOMY_UPGRADE ||
            (priority == AiSpendPriority.P3_CORE_INFRA_AND_PRODUCTION && isFirstEmpireProductionSlot)
        ) {
            return true
        }

        // Comfortable cash cushion above item price (> 1.35x + reserve, after all in-transit build reservations) safely absorbs upfront purchase
        if (available >= price * 1.35 + emergencyReserveCredits) {
            return true
        }

        return (activeBurnPerSecond + max(0.0, candidateBurnPerSecond)) <= allowedBurnPerSecond
    }

    /** Records an upfront-charged `ProduceAction` / `UpgradeAction` / `UnitAction` accepted on this step. */
    fun recordImmediateSpend(price: Long, addedBurnPerSecond: Double) {
        if (!hasFiniteCredits) return
        committedImmediateSpendThisStep += max(0L, price).toDouble()
        if (!isInfiniteBypass) {
            activeBurnPerSecond += max(0.0, addedBurnPerSecond)
        }
    }

    /** Records an upfront refund from cancelling a queued production item on this step (`P0` emergency recovery). */
    fun recordImmediateRefund(refundedPrice: Long) {
        if (!hasFiniteCredits) return
        committedImmediateSpendThisStep -= max(0L, refundedPrice).toDouble()
    }

    /** Records a newly issued `BuildAction` whose price will be charged when the builder arrives on site. */
    fun recordInTransitBuildReservation(sitePrice: Long, addedBurnPerSecond: Double) {
        if (!hasFiniteCredits) return
        reservedInTransitCredits += max(0L, sitePrice).toDouble()
        if (!isInfiniteBypass) {
            activeBurnPerSecond += max(0.0, addedBurnPerSecond)
        }
    }

    companion object {
        const val INFINITE_CREDITS_THRESHOLD: Long = 100_000_000L
        const val HIGH_FUNDS_SURPLUS_THRESHOLD: Double = 20_000.0
        private const val MIN_BASELINE_BURN_PER_SECOND: Double = 32.0

        fun evaluate(
            context: AiMatchContext,
            roster: AiRosterIndex,
            profile: BasicAiProfile,
            observation: PlayerObservation,
        ): AiEconomyBudget {
            val defs = context.unitDefinitions
            val intros = context.unitIntrospections
            val rawCredits = observation.credits ?: observation.balance?.toDouble()
            val infiniteBypass = rawCredits == null ||
                context.rules.startingCredits >= INFINITE_CREDITS_THRESHOLD ||
                rawCredits >= INFINITE_CREDITS_THRESHOLD.toDouble()
            val currentCredits = rawCredits ?: INFINITE_CREDITS_THRESHOLD.toDouble()

            var grossIncome = 0.0
            var inTransitBuildReserved = 0.0
            var activeBurn = 0.0
            val activeFoundationIds = HashSet<String>()
            val countedBlueprintIds = HashSet<String>()
            val ownAliveById = LinkedHashMap<String, com.rustedwarfare.reforge.core.sim.UnitObservation>()
            for (u in observation.units) {
                if (u.alive && u.ownerPlayerId == context.playerId) {
                    ownAliveById[u.unitId] = u
                }
            }

            for (u in ownAliveById.values) {
                val def = defs[u.typeId] ?: continue
                val intro = intros[u.typeId] ?: def.aiIntrospection()

                if (u.constructionProgress >= 1f && intro.passiveIncomePerSecond > 0.0) {
                    grossIncome += intro.passiveIncomePerSecond * context.rules.incomeMultiplier.toDouble()
                }

                // Track builders walking to place an unpaid foundation (`BUILD`) or actively welding (`CONSTRUCT`)
                var countedFirstUnpaidBuildOnUnit = false
                for (task in u.tasks) {
                    if (task.kind == UnitTaskKind.BUILD) {
                        val bType = task.buildingTypeId ?: continue
                        val bDef = defs[bType] ?: continue
                        val bpId = task.blueprintId
                        if (bpId == null || countedBlueprintIds.add(bpId)) {
                            val bPrice = sitePriceOf(bDef)
                            inTransitBuildReserved += bPrice.toDouble()
                        }
                        if (!countedFirstUnpaidBuildOnUnit) {
                            countedFirstUnpaidBuildOnUnit = true
                            activeBurn += estimateConstructionBurnPerSec(bDef, def)
                        }
                    } else if (task.kind == UnitTaskKind.CONSTRUCT) {
                        val tid = task.targetUnitId
                        if (tid != null && activeFoundationIds.add(tid)) {
                            val targetObs = ownAliveById[tid]
                            val bDef = targetObs?.let { defs[it.typeId] }
                            if (bDef != null) {
                                // Already paid on foundation placement; count 25% pacing weight to smooth cadence
                                activeBurn += estimateConstructionBurnPerSec(bDef, def) * 0.25
                            }
                        }
                    }
                }
            }

            // Include unclaimed global blueprints in in-transit reservation (`ENG-P024-005` single source of truth)
            for (bp in observation.constructionBlueprints) {
                if (bp.ownerPlayerId != context.playerId) continue
                if (!countedBlueprintIds.add(bp.blueprintId)) continue
                val bDef = defs[bp.rootTypeId] ?: defs[bp.desiredTypeId] ?: continue
                inTransitBuildReserved += sitePriceOf(bDef).toDouble()
            }

            for (fq in observation.factoryQueues) {
                val head = fq.items.firstOrNull() ?: continue
                val prodDef = defs[head.typeId] ?: continue
                val facObs = ownAliveById[fq.factoryId]
                val facMult = facObs?.let { defs[it.typeId]?.production?.speedMultiplier } ?: 1f
                // Upfront-paid queue item: count 35% throughput pacing weight rather than double-charging full cost
                activeBurn += estimateProductionBurnPerSec(prodDef, facMult) * 0.35
            }

            for (uq in observation.upgradeQueues) {
                val head = uq.items.firstOrNull() ?: continue
                val srcObs = ownAliveById[uq.unitId] ?: continue
                val edge = roster.forwardUpgradesFrom(srcObs.typeId).firstOrNull { it.actionKey == head.actionKey }
                if (edge != null) {
                    activeBurn += edge.price.toDouble() * edge.rate.toDouble() * BasicAiProfile.TICKS_PER_SECOND * 0.25
                }
            }

            return AiEconomyBudget(
                currentCredits = currentCredits,
                hasFiniteCredits = rawCredits != null,
                isInfiniteBypass = infiniteBypass,
                grossIncomePerSecond = grossIncome,
                emergencyReserveCredits = profile.emergencyReserveCredits,
                bufferWindowSeconds = profile.excessBufferWindowSeconds,
                initialReservedInTransitCredits = inTransitBuildReserved,
                initialActiveBurnPerSecond = activeBurn,
            )
        }

        internal fun sitePriceOf(definition: UnitDefinition): Long =
            definition.siteConstruction?.price ?: definition.construction?.price ?: definition.build?.price ?: 0L

        internal fun estimateConstructionBurnPerSec(
            buildingDef: UnitDefinition,
            builderDef: UnitDefinition? = null,
        ): Double {
            val price = sitePriceOf(buildingDef).toDouble()
            val rate = (buildingDef.siteConstruction?.rate ?: buildingDef.construction?.rate ?: 0.001f).toDouble()
            val mult = (builderDef?.builder?.buildSpeedMultiplier ?: 1f).toDouble()
            return price * rate * mult * BasicAiProfile.TICKS_PER_SECOND
        }

        internal fun estimateProductionBurnPerSec(
            unitDef: UnitDefinition,
            factorySpeedMultiplier: Float = 1f,
        ): Double {
            val price = (unitDef.build?.price ?: unitDef.construction?.price ?: 0L).toDouble()
            val rate = (unitDef.build?.rate ?: unitDef.construction?.rate ?: 0.002f).toDouble()
            return price * rate * factorySpeedMultiplier.toDouble() * BasicAiProfile.TICKS_PER_SECOND
        }
    }
}
