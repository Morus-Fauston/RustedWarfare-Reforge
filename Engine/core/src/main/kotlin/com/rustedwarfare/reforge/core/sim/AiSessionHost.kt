package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.AiMatchRulesSummary
import com.rustedwarfare.reforge.core.ai.AiSeatSummary
import com.rustedwarfare.reforge.core.ai.NoOpAiController
import com.rustedwarfare.reforge.core.ai.UnitSkillPolicy
import com.rustedwarfare.reforge.core.content.AiUnitIntrospection
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import java.util.Collections

/**
 * Deep module owning AI controller & unit-skill-policy registration, deterministic per-seat PRNG,
 * static opening spawn-point clustering, and multi-seat step-start atomic batch submission
 * (`ENG-P024-001` / `ADR-019` / `ADR-020`).
 */
internal class AiSessionHost(private val context: SimulationContext) {
    private val aiControllers = linkedMapOf<String, AiController>()
    private val unitSkillPoliciesByPlayer = linkedMapOf<String, LinkedHashMap<String, UnitSkillPolicy>>()
    private var aiActionSequence: Long = 0L
    private var aiStaticIntrospections: Map<String, AiUnitIntrospection> = emptyMap()
    private var aiInitialSpawnPointsByPlayer: Map<String, List<Position>> = emptyMap()
    internal var inAiBatchSubmission: Boolean = false
        private set
    private var aiBatchDirtiedObservation: Boolean = false

    internal fun onWorldInitializing(nextScenario: Scenario) {
        aiControllers.clear()
        unitSkillPoliciesByPlayer.clear()
        aiActionSequence = 0L
        inAiBatchSubmission = false
        aiBatchDirtiedObservation = false
        aiStaticIntrospections = Collections.unmodifiableMap(
            nextScenario.unitDefinitions.mapValuesTo(LinkedHashMap(nextScenario.unitDefinitions.size)) { (_, def) ->
                def.aiIntrospection()
            },
        )
        aiInitialSpawnPointsByPlayer = computeInitialSpawnPointsByPlayer(nextScenario)
    }

    internal fun registerDefaultControllers(world: WorldHandle, nextScenario: Scenario) {
        for (player in nextScenario.players) {
            if (player.control == PlayerControl.AI) {
                aiControllers[player.playerId] = NoOpAiController
                NoOpAiController.onMatchStart(createAiMatchContext(world, nextScenario, player))
            }
        }
    }

    internal fun onWorldClosed() {
        aiControllers.values.forEach { runCatching { it.onMatchEnd() } }
        aiControllers.clear()
        unitSkillPoliciesByPlayer.clear()
        aiActionSequence = 0L
        aiStaticIntrospections = emptyMap()
        aiInitialSpawnPointsByPlayer = emptyMap()
        inAiBatchSubmission = false
        aiBatchDirtiedObservation = false
    }

    internal fun markDirtyIfInBatch(): Boolean {
        if (!inAiBatchSubmission) return false
        aiBatchDirtiedObservation = true
        return true
    }

    /**
     * Registers or replaces the pluggable [AiController] for a declared [PlayerControl.AI] seat.
     * Never exposes [SimulationContext] or [MapDefinition] to the controller.
     */
    fun registerAiController(world: WorldHandle, playerId: String, controller: AiController) {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        val player = input.players.firstOrNull { it.playerId == playerId }
            ?: throw IllegalArgumentException("Unknown player '$playerId'")
        require(player.control == PlayerControl.AI) {
            "AiController can only be registered on a PlayerControl.AI seat ('$playerId' is ${player.control})"
        }
        aiControllers[playerId]?.takeIf { it !== controller }?.onMatchEnd()
        aiControllers[playerId] = controller
        controller.onMatchStart(createAiMatchContext(world, input, player))
    }

    fun aiControllerFor(world: WorldHandle, playerId: String): AiController? {
        context.checkKnowledgeWorld(world)
        return aiControllers[playerId]
    }

    /** Registers an optional per-unit-type [UnitSkillPolicy] for a declared [PlayerControl.AI] seat. */
    fun registerUnitSkillPolicy(world: WorldHandle, playerId: String, unitTypeId: String, policy: UnitSkillPolicy) {
        context.checkKnowledgeWorld(world)
        val input = checkNotNull(context.currentScenario)
        val player = input.players.firstOrNull { it.playerId == playerId }
            ?: throw IllegalArgumentException("Unknown player '$playerId'")
        require(player.control == PlayerControl.AI) {
            "UnitSkillPolicy can only be registered on a PlayerControl.AI seat ('$playerId' is ${player.control})"
        }
        unitSkillPoliciesByPlayer.getOrPut(playerId) { linkedMapOf() }[unitTypeId] = policy
    }

    private fun createAiMatchContext(world: WorldHandle, input: Scenario, player: Player): AiMatchContext {
        val pid = player.playerId
        val seats = input.players
            .filter { MatchRuleEngine.isParticipantPlayer(it) }
            .map { AiSeatSummary(it.playerId, it.teamId, it.control) }
        val rulesSummary = AiMatchRulesSummary(
            winMode = input.matchRulesContract?.winMode ?: MatchWinMode.SANDBOX,
            noNukes = !input.nukesEnabled,
            incomeMultiplier = input.matchRulesContract?.incomeMultiplier ?: 1.0f,
            startingCredits = input.economyContract?.initialBalances?.get(pid) ?: 0L,
            mapWidthTiles = input.map.widthTiles,
            mapHeightTiles = input.map.heightTiles,
            tileWidth = input.map.tileWidth,
            tileHeight = input.map.tileHeight,
        )
        return AiMatchContext(
            playerId = pid,
            teamId = player.teamId,
            seats = seats,
            initialSpawnPointsByPlayer = aiInitialSpawnPointsByPlayer,
            unitDefinitions = input.unitDefinitions,
            unitIntrospections = aiStaticIntrospections,
            random = createDeterministicAiRandom(input, pid),
            rules = rulesSummary,
            navigationTerrainLookup = { movementType ->
                context.checkKnowledgeWorld(world)
                val currentInput = checkNotNull(context.currentScenario)
                IsolatedAiNavigationTerrain(context.movementPlanning.sharedFlowTerrainFor(pid, currentInput.map, movementType))
            },
        )
    }

    private class IsolatedAiNavigationTerrain(
        private val delegate: AuthorizedNavigationTerrain,
    ) : AuthorizedNavigationTerrain by delegate

    private fun createDeterministicAiRandom(input: Scenario, playerId: String): kotlin.random.Random {
        val baseSeed = input.combatContract?.worldSeed?.toLong() ?: fnv1a64(input.scenarioId)
        val combined = baseSeed xor (fnv1a64(playerId) * -7046029254386353131L)
        return kotlin.random.Random(splitMix64(combined))
    }

    private fun fnv1a64(text: String): Long {
        var h = -3750763034362895579L
        for (i in 0 until text.length) {
            h = h xor text[i].code.toLong()
            h *= 1099511628211L
        }
        return h
    }

    private fun splitMix64(value: Long): Long {
        var z = value + -7046029254386353131L
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    private fun computeInitialSpawnPointsByPlayer(input: Scenario): Map<String, List<Position>> {
        val participantPlayers = input.players.filter { MatchRuleEngine.isParticipantPlayer(it) }
        val clusterRadiusSq = 160.0 * 160.0
        val out = LinkedHashMap<String, List<Position>>(participantPlayers.size)
        for ((seatIdx, player) in participantPlayers.withIndex()) {
            val pid = player.playerId
            val seatSpawns = input.units.filter { it.ownerPlayerId == pid }
            val candidatePositions: List<Position> = if (seatSpawns.isNotEmpty()) {
                // Only expose static starting base buildings as public spawn anchors when any building exists,
                // so scattered non-building mobile units (e.g. ambush units in black fog) are never leaked to AI.
                val anchorSpawns = seatSpawns
                    .filter { input.unitDefinitions[it.typeId]?.building != null }
                    .ifEmpty { seatSpawns }
                anchorSpawns.sortedWith(
                    compareBy<UnitSpawn> { spawn ->
                        val def = input.unitDefinitions[spawn.typeId]
                        when {
                            def?.building != null && def.production != null -> 0
                            def?.building != null -> 1
                            def?.builder != null -> 2
                            else -> 3
                        }
                    }.thenBy { it.unitId },
                ).map { it.position }
            } else {
                val parsedZeroBased = pid.removePrefix("p").toIntOrNull()?.minus(1)?.takeIf { it >= 0 }
                val primaryTag = (parsedZeroBased ?: seatIdx).toString()
                val matched = input.map.startingUnits.filter { it.team == primaryTag }.ifEmpty {
                    val fallbackTag = seatIdx.toString()
                    if (fallbackTag != primaryTag) input.map.startingUnits.filter { it.team == fallbackTag } else emptyList()
                }
                matched
                    .sortedWith(compareBy<com.rustedwarfare.reforge.core.content.MapStartingUnit>({ it.row }, { it.col }))
                    .map { Position(it.worldX, it.worldY) }
            }
            val anchors = ArrayList<Position>()
            for (pos in candidatePositions) {
                val nearExisting = anchors.any { anchor ->
                    val dx = pos.x - anchor.x
                    val dy = pos.y - anchor.y
                    dx * dx + dy * dy <= clusterRadiusSq
                }
                if (!nearExisting) {
                    anchors += pos
                }
            }
            out[pid] = Collections.unmodifiableList(anchors)
        }
        return Collections.unmodifiableMap(out)
    }

    private fun dispatchAiGroupMove(
        handle: WorldHandle,
        pid: String,
        sink: AiCommandSink,
        unitIds: Collection<String>,
        target: Position,
        cohortEscort: Boolean,
        append: Boolean,
        attackMove: Boolean,
    ): List<ActionResult> {
        if (unitIds.isEmpty()) return emptyList()
        val distinctIds = LinkedHashSet(unitIds)
        val group = if (distinctIds.size >= 2) {
            context.requestGroupMove(pid, distinctIds, target, cohortEscort)
        } else null
        val results = ArrayList<ActionResult>(distinctIds.size)
        val prefix = if (attackMove) "gamove" else "gmove"
        for (uid in distinctIds) {
            val actionId = sink.nextActionId(prefix)
            val result = if (attackMove) {
                val action = AttackMoveAction(
                    actionId = actionId,
                    actorPlayerId = pid,
                    unitId = uid,
                    target = target,
                    world = handle,
                    cohortEscort = cohortEscort,
                    append = append,
                )
                if (group != null && uid in group.members) context.submitGroupAttackMove(action, group) else context.submit(action)
            } else {
                val action = MoveAction(
                    actionId = actionId,
                    actorPlayerId = pid,
                    unitId = uid,
                    target = target,
                    world = handle,
                    cohortEscort = cohortEscort,
                    append = append,
                )
                if (group != null && uid in group.members) context.submitGroupMove(action, group) else context.submit(action)
            }
            results += result
        }
        return Collections.unmodifiableList(results)
    }

    private data class ActiveAiSeatExecution(
        val playerId: String,
        val controller: AiController,
        val runController: Boolean,
        val policies: LinkedHashMap<String, UnitSkillPolicy>?,
        var baselineObservation: PlayerObservation? = null,
    )

    internal fun runRegisteredAiControllers(upcomingStepIndex: Long) {
        val input = context.currentScenario ?: return
        if (input.map.isStrategicAiDisabled) return
        if (context.matchRules.isMatchFinished) return
        val handle = context.activeWorldOrNull ?: return
        var activeSeats: ArrayList<ActiveAiSeatExecution>? = null
        for (i in 0 until input.players.size) {
            val player = input.players[i]
            if (player.control != PlayerControl.AI) continue
            val pid = player.playerId
            if (context.matchRules.isPlayerEliminated(pid)) continue
            val controller = aiControllers[pid] ?: NoOpAiController
            val runController = controller !== NoOpAiController && controller.shouldRun(upcomingStepIndex)
            val playerPolicies = unitSkillPoliciesByPlayer[pid]?.takeIf { it.isNotEmpty() }
            if (!runController && playerPolicies == null) continue
            val list = activeSeats ?: ArrayList<ActiveAiSeatExecution>(input.players.size).also { activeSeats = it }
            list.add(ActiveAiSeatExecution(pid, controller, runController, playerPolicies))
        }
        val seatsToRun = activeSeats ?: return
        val (sharedBaselineObs, sharedCommitted) = context.observations.captureBaselineForAiControllers()
        context.observations.materializeRetainedSnapshotsBeforeInPlaceMutation()
        val sharedOwners = context.observations.buildActionResultOwners(sharedBaselineObs, sharedCommitted)
        val (sharedReclaimed, sharedNativePlacements) = context.observations.buildUnitVisibilityMetadata()
        // Pre-project every qualifying AI seat's PlayerObservation BEFORE executing any seat's onStep/policy
        // so immediate actions submitted by an earlier seat (e.g. CancelConstructionAction, attachment offset,
        // or SurrenderAction) never leak into or tear a later seat's step-start observation.
        for (seatIdx in 0 until seatsToRun.size) {
            val seat = seatsToRun[seatIdx]
            seat.baselineObservation = context.observations.observePlayerWithBaseline(
                world = handle,
                input = input,
                playerId = seat.playerId,
                observation = sharedBaselineObs,
                committed = sharedCommitted,
                owners = sharedOwners,
                reclaimedOwners = sharedReclaimed,
                nativeTransportPlacements = sharedNativePlacements,
            )
        }
        inAiBatchSubmission = true
        aiBatchDirtiedObservation = false
        try {
            for (seatIdx in 0 until seatsToRun.size) {
                if (context.matchRules.isMatchFinished) break
                val seat = seatsToRun[seatIdx]
                val pid = seat.playerId
                if (context.matchRules.isPlayerEliminated(pid)) continue
                val obs = checkNotNull(seat.baselineObservation)
                val sink = object : AiCommandSink {
                    override val world: WorldHandle get() = handle
                    override val playerId: String get() = pid

                    override fun nextActionId(prefix: String): String {
                        val sanitized = prefix.filter {
                            (it in 'A'..'Z') || (it in 'a'..'z') || (it in '0'..'9') || it == '.' || it == '_' || it == ':' || it == '-'
                        }.ifEmpty { "ai" }
                        aiActionSequence = Math.incrementExact(aiActionSequence)
                        return "$sanitized:$pid:${context.stepIndex}:$aiActionSequence"
                    }

                    override fun submit(action: Action): ActionResult {
                        if (action.actorPlayerId != pid) {
                            return ActionResult.Rejected(
                                action.actionId,
                                SimulationError("actor-mismatch", "AiCommandSink for '$pid' cannot submit on behalf of '${action.actorPlayerId}'"),
                            )
                        }
                        return context.submit(action)
                    }

                    override fun submitGroupMove(
                        unitIds: Collection<String>,
                        target: Position,
                        cohortEscort: Boolean,
                        append: Boolean,
                    ): List<ActionResult> = dispatchAiGroupMove(
                        handle = handle,
                        pid = pid,
                        sink = this,
                        unitIds = unitIds,
                        target = target,
                        cohortEscort = cohortEscort,
                        append = append,
                        attackMove = false,
                    )

                    override fun submitGroupAttackMove(
                        unitIds: Collection<String>,
                        target: Position,
                        cohortEscort: Boolean,
                        append: Boolean,
                    ): List<ActionResult> = dispatchAiGroupMove(
                        handle = handle,
                        pid = pid,
                        sink = this,
                        unitIds = unitIds,
                        target = target,
                        cohortEscort = cohortEscort,
                        append = append,
                        attackMove = true,
                    )
                }
                if (seat.runController) {
                    seat.controller.onStep(obs, sink)
                }
                val playerPolicies = seat.policies
                if (playerPolicies != null && !context.matchRules.isMatchFinished && !context.matchRules.isPlayerEliminated(pid)) {
                    for (unit in obs.units) {
                        if (!unit.alive || unit.ownerPlayerId != pid) continue
                        val policy = playerPolicies[unit.typeId] ?: continue
                        policy.decideAction(obs, unit, sink)
                    }
                }
            }
        } finally {
            inAiBatchSubmission = false
            if (aiBatchDirtiedObservation) {
                aiBatchDirtiedObservation = false
                context.clearLatestObservation()
            }
        }
    }
}
