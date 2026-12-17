package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position

/**
 * Optional tactical threat hints fed from the combat/recon module (`ENG-P022-004`) into
 * [AiBuildAndProductionPlanner] to bias anti-air/counter production and rally vectors.
 */
data class AiTacticalProductionHints(
    val enemyAirThreatWeight: Double = 0.0,
    val enemySubThreatWeight: Double = 0.0,
    val preferredCounterDomain: AiCombatDomain? = null,
    val primaryFrontTarget: Position? = null,
    val assaultStrengthMultiplier: Double = 1.0,
    val rememberedHostileBuildingAnchors: List<Pair<Position, String?>> = emptyList(),
) {
    fun activeRememberedHostileBuildingPositions(
        context: AiMatchContext,
        observation: PlayerObservation?,
    ): List<Position> = rememberedHostileBuildingAnchors.mapNotNull { (pos, ownerId) ->
        if (ownerId == null || AiActiveHostileAnchors.isActiveHostilePlayer(context, observation, ownerId)) {
            pos
        } else {
            null
        }
    }

    companion object {
        val NONE = AiTacticalProductionHints()
    }
}

internal data class PendingBuildIntent(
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
 * (`ENG-P022-003` / `ENG-P024-002` / `SPEC §3.2`–`§3.3`).
 *
 * Thin facade coordinating [AiConstructionDispatcher], [AiFactoryProductionDirector], and
 * [AiEconomyExpansionPolicy] while preserving zero hardcoded unit IDs and zero fog maphack.
 */
class AiBuildAndProductionPlanner(
    val placementAdvisor: AiPlacementAdvisor = AiPlacementAdvisor(),
) {
    internal val reachability = AiReachabilityAndGeometry()
    internal val nonceSequence = AiNonceSequence()
    internal val construction = AiConstructionDispatcher(placementAdvisor, nonceSequence)
    internal val production = AiFactoryProductionDirector(placementAdvisor, reachability, nonceSequence)
    internal val economyPolicy = AiEconomyExpansionPolicy(construction, production, reachability)

    internal fun activeCooldownCellCount(): Int = construction.activeCooldownCellCount()

    fun runEconomyAndBuildStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
        hints: AiTacticalProductionHints = AiTacticalProductionHints.NONE,
        unitPartition: AiStepUnitPartition? = null,
    ): AiStepExecutionContext? = economyPolicy.runEconomyAndBuildStep(
        context = context,
        roster = roster,
        profile = profile,
        observation = observation,
        sink = sink,
        hints = hints,
        unitPartition = unitPartition,
    )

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
    ): AiStepExecutionContext? = economyPolicy.runRallyAndProductionStep(
        context = context,
        roster = roster,
        profile = profile,
        observation = observation,
        sink = sink,
        budgetOverride = budgetOverride,
        domainOverride = domainOverride,
        hints = hints,
        unitPartition = unitPartition,
    )
}
