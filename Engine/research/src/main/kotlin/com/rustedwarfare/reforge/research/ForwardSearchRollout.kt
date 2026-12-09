package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.SearchForkDeterminizationBuilder
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.WorldHandle

/**
 * Candidate root action sequence evaluated by [ForwardSearchRolloutEvaluator] during Track B
 * imperfect-information lookahead (`ADR-024 §2.4` / `ENG-P027-008`).
 *
 * [actionBuilder] receives the freshly forked clone's [WorldHandle] and current `stepIndex` so
 * generated [Action]s are bound exclusively to the clone capability and never touch the parent world.
 */
data class ForwardSearchCandidate(
    val candidateId: String,
    val actionBuilder: (cloneWorld: WorldHandle, startStepIndex: Long) -> List<Action>,
) {
    init {
        require(candidateId.isNotBlank()) { "candidateId must not be blank" }
    }
}

/** Evaluated score, rejected action count, and rollout digests for a single [ForwardSearchCandidate]. */
data class ForwardSearchCandidateResult(
    val candidateId: String,
    val meanScore: Double,
    val rolloutScores: List<Double>,
    val terminalSha256ByDeterminization: List<String>,
    val rejectedActionCount: Int = 0,
)

/** Result of evaluating all candidate actions via fog-safe forward-search clones. */
data class ForwardSearchDecision(
    val perspectivePlayerId: String,
    val bestCandidateId: String,
    val bestScore: Double,
    val candidates: List<ForwardSearchCandidateResult>,
)

/**
 * Minimal Track B forward-search (IS-MCTS / RHEA 1-ply rollout) evaluator built exclusively atop
 * [SimulationContext.forkForForwardSearch] (`ADR-024 §2.4` / `ENG-P027-008`).
 *
 * Guarantees:
 * - Never mutates or pollutes the parent [SimulationContext].
 * - Never observes enemy state outside [perspectivePlayerId]'s authorized [PlayerObservation]
 *   (all hidden enemy units, submerged submarines, unseen bases, enemy queues, and parent RNG are
 *   physically scrubbed inside [SimulationContext.forkForForwardSearch]).
 * - Supports multiple determinization samples (`determinizationSeeds`) with an optional
 *   [SearchForkDeterminizationBuilder] hook and automatic clone cleanup (`close()`).
 * - Under [com.rustedwarfare.reforge.core.sim.MatchWinMode.STANDARD] /
 *   [com.rustedwarfare.reforge.core.sim.MatchWinMode.ELIMINATION], callers should sample hypothesized
 *   enemy bases inside fog via `determinizationHook` so fog-erased opponents are not immediately
 *   eliminated on the first rollout tick.
 */
class ForwardSearchRolloutEvaluator(
    private val horizonSteps: Int = 60,
    private val stepDelta: Double = 1.0,
    private val deltaUnit: String = "sim-tick",
    private val evaluator: (perspectivePlayerId: String, observation: PlayerObservation) -> Double =
        ::defaultMaterialAndEconomyScore,
) {
    init {
        require(horizonSteps >= 1) { "horizonSteps must be >= 1" }
        require(stepDelta > 0.0 && stepDelta.isFinite()) { "stepDelta must be positive and finite" }
        require(deltaUnit.isNotBlank()) { "deltaUnit must not be blank" }
    }

    fun selectBest(
        context: SimulationContext,
        perspectivePlayerId: String,
        candidates: List<ForwardSearchCandidate>,
        determinizationSeeds: List<Int>,
        determinizationHook: ((SearchForkDeterminizationBuilder) -> Unit)? = null,
    ): ForwardSearchDecision {
        require(candidates.isNotEmpty()) { "candidates must not be empty" }
        require(determinizationSeeds.isNotEmpty()) { "determinizationSeeds must not be empty" }

        val evaluated = ArrayList<ForwardSearchCandidateResult>(candidates.size)
        for (candidate in candidates) {
            val scores = ArrayList<Double>(determinizationSeeds.size)
            val digests = ArrayList<String>(determinizationSeeds.size)
            var rejectedActions = 0
            for (seed in determinizationSeeds) {
                val clone = context.forkForForwardSearch(
                    perspectivePlayerId = perspectivePlayerId,
                    searchSeed = seed,
                    determinizationHook = determinizationHook,
                )
                try {
                    val initialObs = clone.observe()
                    val firstStep = if (!clone.hasAdvancedSteps) 0L else initialObs.stepIndex + 1L
                    val actions = candidate.actionBuilder(clone.world, firstStep)
                    for (action in actions) {
                        val res = clone.submit(action)
                        if (res !is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted) {
                            rejectedActions++
                        }
                    }
                    for (i in 0 until horizonSteps) {
                        clone.advance(Step(firstStep + i.toLong(), stepDelta, deltaUnit))
                    }
                    val playerObs = clone.observePlayer(clone.world, perspectivePlayerId)
                    scores.add(evaluator(perspectivePlayerId, playerObs))
                    digests.add(ResearchStateHash.simulationStateSha256(clone))
                } finally {
                    clone.close()
                }
            }
            val mean = scores.sum() / scores.size.toDouble()
            evaluated.add(
                ForwardSearchCandidateResult(
                    candidateId = candidate.candidateId,
                    meanScore = mean,
                    rolloutScores = scores,
                    terminalSha256ByDeterminization = digests,
                    rejectedActionCount = rejectedActions,
                ),
            )
        }

        val best = evaluated.maxWith(
            compareBy<ForwardSearchCandidateResult> { it.meanScore }
                .thenByDescending { it.candidateId },
        )
        return ForwardSearchDecision(
            perspectivePlayerId = perspectivePlayerId,
            bestCandidateId = best.candidateId,
            bestScore = best.meanScore,
            candidates = evaluated,
        )
    }

    companion object {
        /**
         * Default fog-safe heuristic evaluating authorized [PlayerObservation]: own living HP &
         * credits minus visible enemy living HP.
         */
        fun defaultMaterialAndEconomyScore(
            perspectivePlayerId: String,
            observation: PlayerObservation,
        ): Double {
            var ownScore = (observation.credits ?: observation.balance?.toDouble() ?: 0.0) * 0.25
            var visibleEnemyScore = 0.0
            for (u in observation.units) {
                if (!u.alive) continue
                val hp = u.health ?: 100.0
                if (u.ownerPlayerId == perspectivePlayerId) {
                    ownScore += hp
                } else {
                    visibleEnemyScore += hp
                }
            }
            return ownScore - visibleEnemyScore
        }
    }
}
