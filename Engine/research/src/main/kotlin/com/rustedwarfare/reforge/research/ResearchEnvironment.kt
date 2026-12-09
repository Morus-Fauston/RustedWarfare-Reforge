package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AttackAction
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.BlueprintRecruitmentScope
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.CancelBlueprintAction
import com.rustedwarfare.reforge.core.sim.HoldPositionAction
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.Observation
import com.rustedwarfare.reforge.core.sim.PlaceBlueprintAction
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.StopAction
import java.security.MessageDigest
import java.util.Collections

/**
 * Three-tier action space accepted by [ResearchEnvironment.step] (`ADR-024 §2.4` / `ENG-P027-009`):
 * - **Level 1 (Atomic)**: [Move], [AttackMove], [Attack], [Produce], [Build], [Stop], [HoldPosition]
 * - **Level 2 (Shared Flow-Field Group Orders)**: [GroupMove], [GroupAttackMove]
 * - **Level 3 (Global Construction Blueprints)**: [PlaceBlueprint], [CancelBlueprint]
 */
sealed interface ResearchAction {
    // Level 1: Atomic per-unit commands
    data class Move(
        val unitId: String,
        val targetX: Double,
        val targetY: Double,
        val append: Boolean = false,
    ) : ResearchAction

    data class AttackMove(
        val unitId: String,
        val targetX: Double,
        val targetY: Double,
        val append: Boolean = false,
    ) : ResearchAction

    data class Attack(
        val unitId: String,
        val targetUnitId: String,
        val append: Boolean = false,
    ) : ResearchAction

    data class Produce(
        val factoryUnitId: String,
        val unitTypeId: String,
    ) : ResearchAction

    data class Build(
        val builderUnitId: String,
        val buildingTypeId: String,
        val targetX: Double,
        val targetY: Double,
        val append: Boolean = false,
    ) : ResearchAction

    data class Stop(val unitId: String) : ResearchAction

    data class HoldPosition(val unitId: String) : ResearchAction

    // Level 2: Shared flow-field multi-unit group orders
    data class GroupMove(
        val unitIds: List<String>,
        val targetX: Double,
        val targetY: Double,
        val cohortEscort: Boolean = false,
        val append: Boolean = false,
    ) : ResearchAction

    data class GroupAttackMove(
        val unitIds: List<String>,
        val targetX: Double,
        val targetY: Double,
        val cohortEscort: Boolean = false,
        val append: Boolean = false,
    ) : ResearchAction

    // Level 3: Global construction blueprint planning
    data class PlaceBlueprint(
        val desiredTypeId: String,
        val targetX: Double,
        val targetY: Double,
        val recruitmentScope: BlueprintRecruitmentScope = BlueprintRecruitmentScope.GLOBAL_PLAN,
    ) : ResearchAction

    data class CancelBlueprint(val blueprintIds: List<String>) : ResearchAction
}

/** Per-step and cumulative illegal-command rejection accounting. */
data class IllegalActionStats(
    val stepAcceptedCount: Int,
    val stepRejectedCount: Int,
    val totalRejectedCount: Int,
    val stepRejectionReasons: Map<String, Int>,
    val totalRejectionReasons: Map<String, Int>,
)

/**
 * Fog-restricted observation authorized strictly for the evaluated agent (`ADR-024 §2.4`).
 * Never exposes unseen enemy units, fogged enemy credits, or hidden map truth.
 */
data class PlayerAuthorizedObservation(
    val playerId: String,
    val stepIndex: Long,
    val simulationTime: Double,
    val credits: Double,
    val playerObservation: PlayerObservation,
    val flatBuffer: FlatObservationBuffer,
)

/**
 * Omniscient evaluation metrics reserved strictly for offline scoring, reward shaping, and
 * benchmark logging—never fed as agent input.
 */
data class OmniscientEvalMetrics(
    val stepIndex: Long,
    val simulationTime: Double,
    val done: Boolean,
    val matchOutcomeKind: String,
    val winnerPlayerId: String?,
    val ownAliveUnits: Int,
    val enemyAliveUnits: Int,
    val ownTotalHp: Double,
    val enemyTotalHp: Double,
    val ownCredits: Double,
    val enemyCredits: Double,
    val stateSha256: String,
)

/** Combined output of [ResearchEnvironment.reset] and [ResearchEnvironment.step]. */
data class ResearchStepResult(
    val scenarioId: String,
    val seed: Int,
    val done: Boolean,
    val authorizedObservation: PlayerAuthorizedObservation,
    val omniscientMetrics: OmniscientEvalMetrics,
    val illegalActions: IllegalActionStats,
)

/**
 * Track C headless RL / Planning stepping environment (`ADR-024 §2.4` / `ENG-P027-009`).
 *
 * Strictly separates [PlayerAuthorizedObservation] (agent-visible, fog-filtered + zero-copy flat
 * primitive buffers) from [OmniscientEvalMetrics] (offline evaluation & reward shaping), supports
 * all three action tiers (atomic, shared flow-field group moves, global blueprints), and tracks
 * every illegal command rejection with fog-safe reason codes (never leaking fogged enemy existence
 * via `not-owner` vs `unknown-unit`).
 */
class ResearchEnvironment : AutoCloseable {
    private var context: SimulationContext? = null
    private var activeScenario: Scenario? = null
    private var activeSeed: Int = 0
    private var agentPlayerId: String = "p1"
    private var alliedPlayerIds: Set<String> = emptySet()
    private var typeOrdinals: Map<String, Int> = emptyMap()
    private var maxSteps: Int = 2400
    private var actionSeq: Long = 0L
    private var nonceSeq: Long = 0L
    private var totalRejected: Int = 0
    private val totalRejectionReasons = LinkedHashMap<String, Int>()

    /** True once at least one simulation tick has been advanced since the last [reset]. */
    val hasAdvancedSteps: Boolean get() = context?.hasAdvancedSteps == true

    /**
     * Resets the environment to a `RWRE-Bench v1` scenario (or a caller-supplied custom [Scenario]).
     */
    fun reset(
        seed: Int,
        scenarioId: String,
        config: KinematicsExperimentConfig = KinematicsExperimentConfig.DEFAULT,
        agentPlayerId: String = "p1",
        opponentBot: RwreBaselineBot? = null,
        maxStepsOverride: Int? = null,
        customScenario: Scenario? = null,
    ): ResearchStepResult {
        close()
        val scenario = customScenario ?: RwreBenchV1.buildScenario(
            scenarioId = scenarioId,
            seed = seed,
            agentControl = PlayerControl.LOCAL,
            opponentControl = PlayerControl.AI,
        )
        val specMaxSteps = if (customScenario != null) {
            maxStepsOverride ?: 2400
        } else {
            maxStepsOverride ?: RwreBenchV1.spec(scenarioId).defaultMaxSteps
        }
        require(specMaxSteps >= 1) { "maxSteps must be >= 1" }
        val agentSeat = scenario.players.firstOrNull { it.playerId == agentPlayerId }
            ?: throw IllegalArgumentException("Unknown agentPlayerId '$agentPlayerId' in scenario '${scenario.scenarioId}'")

        val init = SimulationContext.initialize(scenario, config)
        require(init is InitResult.Accepted) { "Failed to initialize scenario '${scenario.scenarioId}': $init" }
        val ctx = init.context
        var committed = false
        try {
            val resolvedOpponent = opponentBot ?: if (customScenario == null) {
                RwreBenchV1.spec(scenarioId).defaultOpponent
            } else {
                RwreBaselineBot.IDLE
            }
            for (seat in scenario.players) {
                if (seat.playerId != agentPlayerId && seat.control == PlayerControl.AI) {
                    ctx.registerAiController(ctx.world, seat.playerId, resolvedOpponent.createController())
                }
            }

            this.context = ctx
            this.activeScenario = scenario
            this.activeSeed = seed
            this.agentPlayerId = agentPlayerId
            this.alliedPlayerIds = resolveAllies(scenario, agentSeat.playerId, agentSeat.teamId)
            this.typeOrdinals = scenario.unitDefinitions.keys.sorted().withIndex().associate { (i, k) -> k to i }
            this.maxSteps = specMaxSteps
            this.actionSeq = 0L
            this.nonceSeq = 0L
            this.totalRejected = 0
            this.totalRejectionReasons.clear()
            committed = true

            val initialObs = ctx.observe()
            return buildStepResult(
                ctx = ctx,
                scenario = scenario,
                obs = initialObs,
                stepAccepted = 0,
                stepRejected = 0,
                stepReasons = emptyMap(),
            )
        } finally {
            if (!committed) {
                ctx.close()
                this.context = null
                this.activeScenario = null
            }
        }
    }

    /**
     * Submits [actions] at all three action levels and advances the simulation by [frameSkip] ticks.
     */
    fun step(
        frameSkip: Int = 1,
        actions: List<ResearchAction> = emptyList(),
    ): ResearchStepResult {
        require(frameSkip >= 1) { "frameSkip must be >= 1" }
        val ctx = checkNotNull(context) { "ResearchEnvironment is not initialized; call reset() first" }
        val scenario = checkNotNull(activeScenario)

        val currentObs = ctx.observe()
        val firstStep = if (!ctx.hasAdvancedSteps) 0L else currentObs.stepIndex + 1L
        val preAuthObs = ctx.observePlayer(ctx.world, agentPlayerId)
        val visibleUnitIds = HashSet<String>(preAuthObs.units.size * 2)
        val ownUnitIds = HashSet<String>(preAuthObs.units.size * 2)
        for (u in preAuthObs.units) {
            visibleUnitIds.add(u.unitId)
            if (u.ownerPlayerId == agentPlayerId) {
                ownUnitIds.add(u.unitId)
            }
        }

        var stepAccepted = 0
        var stepRejected = 0
        val stepReasons = LinkedHashMap<String, Int>()
        val stepSubmittedIds = HashSet<String>()
        val stepCountedRejectedIds = HashSet<String>()

        fun recordRejection(actionId: String?, code: String) {
            if (actionId != null && !stepCountedRejectedIds.add(actionId)) return
            stepRejected++
            totalRejected++
            stepReasons[code] = (stepReasons[code] ?: 0) + 1
            totalRejectionReasons[code] = (totalRejectionReasons[code] ?: 0) + 1
        }

        fun submitChecked(actionId: String, submitCall: () -> ActionResult) {
            stepSubmittedIds.add(actionId)
            when (val res = submitCall()) {
                is ActionResult.Accepted -> stepAccepted++
                is ActionResult.Rejected -> recordRejection(actionId, res.error.code)
            }
        }

        fun checkActorAuthorized(actionId: String, actorUnitId: String): Boolean {
            if (actorUnitId in ownUnitIds) return true
            // Fog-safe error code: never distinguish fog-hidden enemy IDs from nonexistent IDs.
            val code = if (actorUnitId in visibleUnitIds) "not-owner" else "unknown-unit"
            recordRejection(actionId, code)
            return false
        }

        for (action in actions) {
            dispatchResearchAction(
                ctx = ctx,
                action = action,
                atStep = firstStep,
                visibleUnitIds = visibleUnitIds,
                checkActorAuthorized = ::checkActorAuthorized,
                submitChecked = ::submitChecked,
                recordRejection = ::recordRejection,
            )
        }

        var lastObs = currentObs
        for (i in 0 until frameSkip) {
            lastObs = ctx.advance(Step(firstStep + i.toLong(), 1.0, "sim-tick"))
            for (ar in lastObs.actionResults) {
                if (ar is ActionResult.Rejected && ar.actionId in stepSubmittedIds) {
                    val alreadyCounted = ar.actionId in stepCountedRejectedIds
                    if (!alreadyCounted) {
                        if (stepAccepted > 0) stepAccepted--
                        recordRejection(ar.actionId, ar.error.code)
                    }
                }
            }
            if (isEpisodeDone(ctx, lastObs)) break
        }

        return buildStepResult(
            ctx = ctx,
            scenario = scenario,
            obs = lastObs,
            stepAccepted = stepAccepted,
            stepRejected = stepRejected,
            stepReasons = stepReasons,
        )
    }

    /** Returns the latest authorized [FlatObservationBuffer] directly for zero-copy JPype consumers. */
    fun currentFlatObservation(): FlatObservationBuffer {
        val ctx = checkNotNull(context) { "ResearchEnvironment is not initialized; call reset() first" }
        val scenario = checkNotNull(activeScenario)
        val pObs = ctx.observePlayer(ctx.world, agentPlayerId)
        return FlatObservationEncoder.encode(
            playerId = agentPlayerId,
            alliedPlayerIds = alliedPlayerIds,
            observation = pObs,
            unitDefinitions = scenario.unitDefinitions,
            typeOrdinals = typeOrdinals,
            mapWidthTiles = scenario.map.widthTiles,
            mapHeightTiles = scenario.map.heightTiles,
            totalRejectedActions = totalRejected,
            fallbackBlocking = if (pObs.knowledge == null) scenario.map.blocking else null,
        )
    }

    override fun close() {
        context?.close()
        context = null
        activeScenario = null
    }

    private fun dispatchResearchAction(
        ctx: SimulationContext,
        action: ResearchAction,
        atStep: Long,
        visibleUnitIds: Set<String>,
        checkActorAuthorized: (String, String) -> Boolean,
        submitChecked: (String, () -> ActionResult) -> Unit,
        recordRejection: (String?, String) -> Unit,
    ) {
        val world = ctx.world
        when (action) {
            is ResearchAction.Move -> {
                val aid = nextActionId("mv")
                if (!checkActorAuthorized(aid, action.unitId)) return
                submitChecked(aid) {
                    ctx.submit(
                        MoveAction(aid, agentPlayerId, action.unitId, Position(action.targetX, action.targetY), world, atStep, append = action.append),
                    )
                }
            }
            is ResearchAction.AttackMove -> {
                val aid = nextActionId("amv")
                if (!checkActorAuthorized(aid, action.unitId)) return
                submitChecked(aid) {
                    ctx.submit(
                        AttackMoveAction(aid, agentPlayerId, action.unitId, Position(action.targetX, action.targetY), world, atStep, append = action.append),
                    )
                }
            }
            is ResearchAction.Attack -> {
                val aid = nextActionId("atk")
                if (!checkActorAuthorized(aid, action.unitId)) return
                if (action.targetUnitId !in visibleUnitIds) {
                    recordRejection(aid, "fog-hidden-target")
                    return
                }
                submitChecked(aid) {
                    ctx.submit(AttackAction(aid, agentPlayerId, action.unitId, action.targetUnitId, world, atStep, append = action.append))
                }
            }
            is ResearchAction.Produce -> {
                val aid = nextActionId("prod")
                if (!checkActorAuthorized(aid, action.factoryUnitId)) return
                val nonce = nextHex32("prod|$aid|${action.factoryUnitId}|${action.unitTypeId}")
                submitChecked(aid) {
                    ctx.submit(ProduceAction(aid, agentPlayerId, action.factoryUnitId, action.unitTypeId, nonce, world, atStep))
                }
            }
            is ResearchAction.Build -> {
                val aid = nextActionId("bld")
                if (!checkActorAuthorized(aid, action.builderUnitId)) return
                val nonce = nextHex32("bld|$aid|${action.builderUnitId}|${action.buildingTypeId}")
                submitChecked(aid) {
                    ctx.submit(
                        BuildAction(
                            aid,
                            agentPlayerId,
                            action.builderUnitId,
                            action.buildingTypeId,
                            Position(action.targetX, action.targetY),
                            nonce,
                            world,
                            atStep,
                            append = action.append,
                        ),
                    )
                }
            }
            is ResearchAction.Stop -> {
                val aid = nextActionId("stp")
                if (!checkActorAuthorized(aid, action.unitId)) return
                submitChecked(aid) { ctx.submit(StopAction(aid, agentPlayerId, action.unitId, world, atStep)) }
            }
            is ResearchAction.HoldPosition -> {
                val aid = nextActionId("hld")
                if (!checkActorAuthorized(aid, action.unitId)) return
                submitChecked(aid) { ctx.submit(HoldPositionAction(aid, agentPlayerId, action.unitId, world, atStep)) }
            }
            is ResearchAction.GroupMove -> dispatchGroupOrder(
                ctx, action.unitIds, Position(action.targetX, action.targetY), action.cohortEscort, action.append,
                attackMove = false, atStep, checkActorAuthorized, submitChecked, recordRejection,
            )
            is ResearchAction.GroupAttackMove -> dispatchGroupOrder(
                ctx, action.unitIds, Position(action.targetX, action.targetY), action.cohortEscort, action.append,
                attackMove = true, atStep, checkActorAuthorized, submitChecked, recordRejection,
            )
            is ResearchAction.PlaceBlueprint -> {
                val aid = nextActionId("bp")
                val req = BlueprintPlacementRequest(action.desiredTypeId, Position(action.targetX, action.targetY), action.recruitmentScope)
                submitChecked(aid) { ctx.submit(PlaceBlueprintAction(aid, agentPlayerId, listOf(req), world, atStep)) }
            }
            is ResearchAction.CancelBlueprint -> {
                val aid = nextActionId("cbp")
                if (action.blueprintIds.isEmpty()) {
                    recordRejection(aid, "empty-blueprint-ids")
                    return
                }
                submitChecked(aid) { ctx.submit(CancelBlueprintAction(aid, agentPlayerId, action.blueprintIds.toSet(), world = world, atStep = atStep)) }
            }
        }
    }

    private fun dispatchGroupOrder(
        ctx: SimulationContext,
        unitIds: List<String>,
        target: Position,
        cohortEscort: Boolean,
        append: Boolean,
        attackMove: Boolean,
        atStep: Long,
        checkActorAuthorized: (String, String) -> Boolean,
        submitChecked: (String, () -> ActionResult) -> Unit,
        recordRejection: (String?, String) -> Unit,
    ) {
        if (unitIds.isEmpty()) {
            recordRejection(nextActionId("grp"), "empty-group")
            return
        }
        val authorizedEntries = ArrayList<Pair<String, String>>(unitIds.size)
        for (uid in unitIds) {
            val aid = nextActionId(if (attackMove) "gamv" else "gmv")
            if (checkActorAuthorized(aid, uid)) {
                authorizedEntries.add(aid to uid)
            }
        }
        if (authorizedEntries.isEmpty()) return
        val authorizedUnitIds = authorizedEntries.map { it.second }
        val plan = ctx.requestGroupMove(agentPlayerId, authorizedUnitIds, target, cohortEscort)
        for ((aid, uid) in authorizedEntries) {
            submitChecked(aid) {
                if (attackMove) {
                    val act = AttackMoveAction(aid, agentPlayerId, uid, target, ctx.world, atStep, cohortEscort = cohortEscort, append = append)
                    if (plan != null) ctx.submitGroupAttackMove(act, plan) else ctx.submit(act)
                } else {
                    val act = MoveAction(aid, agentPlayerId, uid, target, ctx.world, atStep, cohortEscort = cohortEscort, append = append)
                    if (plan != null) ctx.submitGroupMove(act, plan) else ctx.submit(act)
                }
            }
        }
    }

    private fun isEpisodeDone(ctx: SimulationContext, obs: Observation): Boolean {
        val outcome = obs.matchOutcome
        if (outcome != null && outcome.kind != MatchOutcomeKind.ONGOING) return true
        return ctx.hasAdvancedSteps && obs.stepIndex + 1L >= maxSteps.toLong()
    }

    private fun buildStepResult(
        ctx: SimulationContext,
        scenario: Scenario,
        obs: Observation,
        stepAccepted: Int,
        stepRejected: Int,
        stepReasons: Map<String, Int>,
    ): ResearchStepResult {
        val pObs = ctx.observePlayer(ctx.world, agentPlayerId)
        val flat = FlatObservationEncoder.encode(
            playerId = agentPlayerId,
            alliedPlayerIds = alliedPlayerIds,
            observation = pObs,
            unitDefinitions = scenario.unitDefinitions,
            typeOrdinals = typeOrdinals,
            mapWidthTiles = scenario.map.widthTiles,
            mapHeightTiles = scenario.map.heightTiles,
            totalRejectedActions = totalRejected,
            fallbackBlocking = if (pObs.knowledge == null) scenario.map.blocking else null,
        )
        val authorized = PlayerAuthorizedObservation(
            playerId = agentPlayerId,
            stepIndex = pObs.stepIndex,
            simulationTime = pObs.simulationTime,
            credits = pObs.credits ?: pObs.balance?.toDouble() ?: 0.0,
            playerObservation = pObs,
            flatBuffer = flat,
        )
        val done = isEpisodeDone(ctx, obs)
        val omniscient = buildOmniscientMetrics(obs, done)
        val illegal = IllegalActionStats(
            stepAcceptedCount = stepAccepted,
            stepRejectedCount = stepRejected,
            totalRejectedCount = totalRejected,
            stepRejectionReasons = Collections.unmodifiableMap(LinkedHashMap(stepReasons)),
            totalRejectionReasons = Collections.unmodifiableMap(LinkedHashMap(totalRejectionReasons)),
        )
        return ResearchStepResult(
            scenarioId = scenario.scenarioId,
            seed = activeSeed,
            done = done,
            authorizedObservation = authorized,
            omniscientMetrics = omniscient,
            illegalActions = illegal,
        )
    }

    private fun buildOmniscientMetrics(obs: Observation, done: Boolean): OmniscientEvalMetrics {
        var ownAlive = 0
        var enemyAlive = 0
        var ownHp = 0.0
        var enemyHp = 0.0
        for (u in obs.units) {
            if (!u.alive) continue
            val hp = u.health ?: 100.0
            if (u.ownerPlayerId == agentPlayerId || u.ownerPlayerId in alliedPlayerIds) {
                ownAlive++
                ownHp += hp
            } else {
                enemyAlive++
                enemyHp += hp
            }
        }
        val ownCredits = obs.economy?.preciseBalances?.get(agentPlayerId)
            ?: obs.economy?.balances?.get(agentPlayerId)?.toDouble()
            ?: 0.0
        var enemyCredits = 0.0
        val balances = obs.economy?.preciseBalances
            ?: obs.economy?.balances?.mapValues { it.value.toDouble() }
            ?: emptyMap()
        for ((pid, bal) in balances) {
            if (pid != agentPlayerId && pid !in alliedPlayerIds) {
                enemyCredits += bal
            }
        }
        val outcome = obs.matchOutcome
        val outcomeKind = outcome?.kind?.name ?: MatchOutcomeKind.ONGOING.name
        val winner = if (outcome != null && outcome.kind != MatchOutcomeKind.ONGOING && outcome.winningPlayerIds.size == 1) {
            outcome.winningPlayerIds.first()
        } else {
            null
        }
        return OmniscientEvalMetrics(
            stepIndex = obs.stepIndex,
            simulationTime = obs.simulationTime,
            done = done,
            matchOutcomeKind = outcomeKind,
            winnerPlayerId = winner,
            ownAliveUnits = ownAlive,
            enemyAliveUnits = enemyAlive,
            ownTotalHp = ownHp,
            enemyTotalHp = enemyHp,
            ownCredits = ownCredits,
            enemyCredits = enemyCredits,
            stateSha256 = ResearchStateHash.observationSha256(obs),
        )
    }

    private fun resolveAllies(scenario: Scenario, selfId: String, selfTeam: String?): Set<String> {
        val out = LinkedHashSet<String>()
        out.add(selfId)
        val validTeam = selfTeam?.takeIf { it.isNotBlank() && !it.equals("neutral", ignoreCase = true) } ?: return out
        for (p in scenario.players) {
            if (p.teamId == validTeam) out.add(p.playerId)
        }
        return out
    }

    private fun nextActionId(prefix: String): String = "env-$prefix-${++actionSeq}"

    private fun nextHex32(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("$seed|${++nonceSeq}".toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val out = CharArray(32)
        for (i in 0 until 16) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }
}
