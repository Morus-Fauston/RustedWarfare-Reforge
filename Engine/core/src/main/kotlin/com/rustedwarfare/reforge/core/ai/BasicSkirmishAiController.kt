package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Shared intra-step mutable execution context passed from [AiBuildAndProductionPlanner] into
 * [AiTacticalModule] on the same simulation step (`ENG-P022-004` / `B-01`).
 *
 * Prevents double-evaluating [AiEconomyBudget] against a stale start-of-step [PlayerObservation],
 * protects `P0` 0-builder emergency spend freeze across modules, and ensures tactical builder
 * maintenance never clobbers builders that just received `BuildAction` / `ResumeConstructionAction`
 * orders earlier in the same tick.
 */
data class AiStepExecutionContext(
    val budget: AiEconomyBudget,
    val committedBuilderIds: Set<String> = emptySet(),
    val freezeNonEmergencySpend: Boolean = false,
    internal val unitPartition: AiStepUnitPartition? = null,
)

internal fun nextAiHex32Nonce(random: Random, stepIndex: Long, nonceSeq: Long): String {
    val hi = random.nextLong() xor stepIndex
    val lo = random.nextLong() xor nonceSeq
    return buildString(32) {
        append(java.lang.Long.toUnsignedString(hi, 16).padStart(16, '0'))
        append(java.lang.Long.toUnsignedString(lo, 16).padStart(16, '0'))
    }
}

/**
 * Returns `true` iff [def] is a dedicated mobile economy builder (`builder`, `builderShip`,
 * `combatEngineer`, `mechEngineer`), excluding both slotted combat parents (`modularSpider`)
 * and non-constructing nano units with empty build menus (`robotCrab`).
 */
internal fun isDedicatedEconomyBuilder(roster: AiRosterIndex, def: UnitDefinition): Boolean =
    def.building == null &&
        def.attachmentModule == null &&
        def.attachmentLayout == null &&
        def.movement.type != MovementType.NONE &&
        roster.builderEntry(def.id) != null

/**
 * Returns `true` iff [entry] is eligible as a mainline combat unit (excludes dedicated unarmed
 * scouts and pure economy builders, while preserving slotted experimental combat parents).
 */
internal fun isMainlineCombatEntry(roster: AiRosterIndex, entry: AiCombatUnitEntry): Boolean =
    !entry.isDedicatedScout && (roster.builderEntry(entry.unitId) == null || entry.hasAttachmentSlots)

/**
 * Pluggable tactical & special-reaction step module hook (`ENG-P022-004` / `SPEC §3.3`–`§3.4`).
 */
interface AiTacticalModule {
    fun onMatchStart(context: AiMatchContext, roster: AiRosterIndex) = Unit

    fun currentProductionHints(): AiTacticalProductionHints = AiTacticalProductionHints.NONE

    fun onTacticalStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
    )

    fun onTacticalStep(
        context: AiMatchContext,
        roster: AiRosterIndex,
        profile: BasicAiProfile,
        observation: PlayerObservation,
        sink: AiCommandSink,
        stepContext: AiStepExecutionContext?,
    ) {
        onTacticalStep(context, roster, profile, observation, sink)
    }

    fun onMatchEnd() = Unit
}

/**
 * Phase IX zero-hardcoding skirmish AI controller (`ENG-P022-003`–`005` / `ADR-019` / `SPEC §3`–`§5`).
 *
 * Schedules slow-cadence economy/construction (`economyPeriodSteps`) and medium-cadence
 * production/tactical (`tacticalPeriodSteps`) passes using collision-free seat-ordinal modulo
 * staggering via [shouldRun] so up to 10 participant seats never spike on the same simulation tick.
 */
class BasicSkirmishAiController(
    val profile: BasicAiProfile = BasicAiProfile.NORMAL,
    val placementAdvisor: AiPlacementAdvisor = AiPlacementAdvisor(),
    val useCohorts: Boolean = true,
    val tacticalModule: AiTacticalModule? = AiTacticalSquadCoordinator(placementAdvisor, useCohorts),
) : AuditedAiController {
    internal val history = DecisionHistory()
    override val latestDecision get() = history.latest
    override fun decisionHistory() = history.snapshot()

    fun phaseFor(unitId: String): SquadPhase? =
        (tacticalModule as? AiTacticalSquadCoordinator)?.squadStatus?.firstOrNull { it.member == unitId }?.phase

    constructor(difficulty: BasicAiDifficulty) : this(BasicAiProfile.forDifficulty(difficulty))

    override val id: String = "basic-skirmish:${profile.difficulty.name.lowercase()}"

    private var matchContext: AiMatchContext? = null
    private var rosterIndex: AiRosterIndex? = null
    internal var buildPlanner: AiBuildAndProductionPlanner? = null
    private val stepUnitPartition = AiStepUnitPartition()

    internal var economyPeriodSteps: Long = max(1L, (profile.economyCadenceSeconds * BasicAiProfile.TICKS_PER_SECOND).roundToLong())
        internal set
    internal var tacticalPeriodSteps: Long = max(1L, (profile.tacticalCadenceSeconds * BasicAiProfile.TICKS_PER_SECOND).roundToLong())
        internal set
    internal var economyPhaseOffset: Long = 0L
        internal set
    internal var tacticalPhaseOffset: Long = 0L
        internal set
    internal var pendingScheduledStep: Long? = null

    internal fun activeCooldownSiteCount(): Int = buildPlanner?.activeCooldownCellCount() ?: 0

    override fun onMatchStart(context: AiMatchContext) {
        history.clear()
        matchContext = context
        val builtRoster = AiRosterIndex.build(context)
        rosterIndex = builtRoster
        buildPlanner = AiBuildAndProductionPlanner(placementAdvisor)
        stepUnitPartition.resetForMatch()
        pendingScheduledStep = null
        tacticalModule?.onMatchStart(context, builtRoster)

        val aiSeats = context.seats.filter { it.control == PlayerControl.AI }
        val totalAi = max(1, aiSeats.size)
        val ordinal = aiSeats.indexOfFirst { it.playerId == context.playerId }.let { idx ->
            if (idx >= 0) idx else Math.floorMod(context.playerId.hashCode(), totalAi)
        }

        val isLargeMultiAiMatch = max(context.rules.mapWidthTiles, context.rules.mapHeightTiles) > 128 && totalAi >= 6
        val baseEPeriod = max(1L, (profile.economyCadenceSeconds * BasicAiProfile.TICKS_PER_SECOND).roundToLong())
        val baseTPeriod = max(1L, (profile.tacticalCadenceSeconds * BasicAiProfile.TICKS_PER_SECOND).roundToLong())
        if (isLargeMultiAiMatch) {
            // On large >128-tile maps with 6+ AI seats, align economy & tactical phase offsets per seat so each
            // seat shares a single step-start observation projection and at most 1 seat runs every ~10 ticks.
            val tPeriod = max(totalAi.toLong() * 2L, (baseTPeriod * 15L) / 8L)
            val ePeriod = max(tPeriod * 2L, ((baseEPeriod + tPeriod - 1L) / tPeriod) * tPeriod)
            tacticalPeriodSteps = tPeriod
            economyPeriodSteps = ePeriod
            val alignedOffset = (1L + (ordinal.toLong() * tPeriod) / totalAi) % tPeriod
            tacticalPhaseOffset = alignedOffset
            economyPhaseOffset = alignedOffset
        } else {
            economyPeriodSteps = baseEPeriod
            tacticalPeriodSteps = baseTPeriod
            // Skip step 0 (initial scenario units deploy during Step 0 before step-1 AI runs) and stagger
            // periodic slow & medium cadences evenly across `[0, period)` so up to 10 AI seats never collide.
            economyPhaseOffset = (1L + (ordinal.toLong() * baseEPeriod) / totalAi) % baseEPeriod
            tacticalPhaseOffset = (1L + ((ordinal.toLong() * baseTPeriod) / totalAi) + max(1L, baseTPeriod / (totalAi * 2L))) % baseTPeriod
        }
    }

    override fun shouldRun(stepIndex: Long): Boolean {
        if (stepIndex < 1L) return false
        val active = isEconomyStep(stepIndex) || isTacticalStep(stepIndex)
        pendingScheduledStep = if (active) stepIndex else null
        return active
    }

    fun isEconomyStep(stepIndex: Long): Boolean {
        if (stepIndex < 1L) return false
        return (stepIndex % economyPeriodSteps) == economyPhaseOffset
    }

    fun isTacticalStep(stepIndex: Long): Boolean {
        if (stepIndex < 1L) return false
        return (stepIndex % tacticalPeriodSteps) == tacticalPhaseOffset
    }

    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
        val scheduledStep = pendingScheduledStep ?: observation.stepIndex
        pendingScheduledStep = null
        if (observation.matchOutcome?.isFinished == true) return
        val ctx = matchContext ?: return
        val roster = rosterIndex ?: return
        val planner = buildPlanner ?: return
        val hints = tacticalModule?.currentProductionHints() ?: AiTacticalProductionHints.NONE
        val willRunEconomy = isEconomyStep(scheduledStep)
        val willRunTactical = isTacticalStep(scheduledStep)
        if (!willRunEconomy && !willRunTactical) return
        stepUnitPartition.populate(ctx, roster, observation)
        if (stepUnitPartition.ownAlive.isEmpty()) return

        // The reference strategy retains its original dispatch policy in paired evaluations.
        val recorder = DecisionRecorder(sink, if (useCohorts) profile.maxCommands else Int.MAX_VALUE)
        var stepContext: AiStepExecutionContext? = null
        val ranEconomy = if (willRunEconomy) {
            stepContext = planner.runEconomyAndBuildStep(
                context = ctx,
                roster = roster,
                profile = profile,
                observation = observation,
                sink = recorder,
                hints = hints,
                unitPartition = stepUnitPartition,
            )
            true
        } else {
            false
        }

        if (willRunTactical) {
            if (!ranEconomy) {
                stepContext = planner.runRallyAndProductionStep(
                    context = ctx,
                    roster = roster,
                    profile = profile,
                    observation = observation,
                    sink = recorder,
                    hints = hints,
                    unitPartition = stepUnitPartition,
                )
            }
            val tacticalStepContext = stepContext ?: AiStepExecutionContext(
                budget = AiEconomyBudget.evaluate(ctx, roster, profile, observation),
                unitPartition = stepUnitPartition,
            )
            tacticalModule?.onTacticalStep(
                context = ctx,
                roster = roster,
                profile = profile,
                observation = observation,
                sink = recorder,
                stepContext = tacticalStepContext,
            )
        }
        if (tacticalModule is AiTacticalSquadCoordinator) recorder.tacticalSummary(tacticalModule, willRunTactical)
        history.add(recorder.finish(observation, stepUnitPartition.ownAlive.size, stepUnitPartition.visibleHostiles.size, profile, scheduledStep))
    }

    override fun onMatchEnd() {
        history.clear()
        tacticalModule?.onMatchEnd()
        stepUnitPartition.resetForMatch()
        matchContext = null
        rosterIndex = null
        buildPlanner = null
    }
}
