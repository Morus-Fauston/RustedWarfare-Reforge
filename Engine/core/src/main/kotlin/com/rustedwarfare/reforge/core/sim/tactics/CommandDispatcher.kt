package com.rustedwarfare.reforge.core.sim.tactics
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * One-shot [Action] authorization, queuing, application, and unit task-queue handoff dispatcher.
 * Blueprint family commands delegate to [PlayerBlueprintCommandHandler]; tactical/move activation,
 * factory rally handoff, and route repair delegate to [MovementCommandHandoff].
 * Continuous tactical execution lives in [TacticalTaskDriver]; sandbox setup injection lives in
 * [SandboxCommandExecutor].
 */
internal class CommandDispatcher(private val context: SimulationContext) {
    internal sealed interface CommandActor {
        data class Available(val unit: MutableUnit) : CommandActor
        data class Denied(val error: SimulationError) : CommandActor
    }

    private val blueprintCommands = PlayerBlueprintCommandHandler(context, this)
    private val movementHandoff = MovementCommandHandoff(context, this)

    fun requestGroupMove(
        actor: String,
        unitIds: Collection<String>,
        click: Position,
        cohortEscort: Boolean = false,
    ): GroupMoveRequest? {
        val input = context.currentScenario ?: return null
        if (context.matchRules.isMatchFinished || context.matchRules.isPlayerEliminated(actor)) return null
        if (!click.x.isFinite() || !click.y.isFinite() ||
            input.players.none { it.playerId == actor && it.control.isCommandCapable }
        ) return null
        val requested = unitIds.toHashSet()
        val members = context.orderedUnits().filter {
            it.unitId in requested && it.ownerPlayerId == actor &&
                ScheduledCommandCapacityValidator.isUnitCommandActive(it) &&
                it.carriedBy == null && it.attachment == null && it.definition.movement.type != MovementType.NONE &&
                it.definition.movement.joinsGroup && !it.definition.movement.ignoreMoves
        }
        if (members.size < 2) return null
        val mapForGroup = input.map
        val gTw = mapForGroup.tileWidth
        val gTh = mapForGroup.tileHeight
        val maxRadiusByMovement = LinkedHashMap<MovementType, Double>()
        val membersByMovement = LinkedHashMap<MovementType, MutableList<MutableUnit>>()
        for (m in members) {
            val mt = UnitLocomotion.movement(m).type
            val r = ChunkedFlowFieldAdapter.flowPassabilityRadius(m, gTw, gTh)
            val prev = maxRadiusByMovement[mt]
            if (prev == null || r > prev) maxRadiusByMovement[mt] = r
            membersByMovement.getOrPut(mt) { mutableListOf() }.add(m)
        }
        val traversalMode = if (cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
        val sharedCorridorRadiusByMovement = if (cohortEscort) {
            val shared = LinkedHashMap<MovementType, Double>()
            for ((mt, layerMembers) in membersByMovement) {
                if (mt == MovementType.AIR || mt == MovementType.NONE || layerMembers.size < 2) continue
                val strictestR = maxRadiusByMovement[mt] ?: continue
                val terrain = context.sharedFlowTerrainFor(actor, mapForGroup, mt)
                val connected = context.flowFields.hasSharedCorridorConnection(
                    terrain = terrain,
                    strictestRadius = strictestR,
                    goalWorld = click,
                    positions = layerMembers.map { it.position },
                )
                if (connected) {
                    shared[mt] = strictestR
                }
            }
            shared
        } else emptyMap()
        val cohortEscortBiasByUnit = if (cohortEscort) CohortCoordinator.computeEscortBiases(members) else emptyMap()
        val cohortStartDistances = if (cohortEscort) {
            members.associate { it.unitId to kotlin.math.hypot(click.x - it.position.x, click.y - it.position.y) }
        } else emptyMap()
        return GroupMoveRequest(
            world = context.world,
            completedStep = context.stepIndex.takeIf { context.hasAdvanced },
            actor = actor,
            click = click,
            members = members.mapTo(hashSetOf()) { it.unitId },
            maxRadiusByMovement = maxRadiusByMovement,
            traversalMode = traversalMode,
            sharedCorridorRadiusByMovement = sharedCorridorRadiusByMovement,
            cohortEscortBiasByUnit = cohortEscortBiasByUnit,
            cohortStartDistances = cohortStartDistances,
        )
    }

    fun requestFormationGroupMove(
        actor: String,
        slotsByUnit: Map<String, Position>,
        midpoint: Position,
        cohortEscort: Boolean = false,
    ): GroupMoveRequest? {
        return formationRequest(actor, slotsByUnit, midpoint, cohortEscort)
    }

    internal fun preValidateCohortBatchUnit(
        action: Action,
        actor: Player,
        append: Boolean,
        includeScheduled: Boolean = true,
    ): SimulationError? = ScheduledCommandCapacityValidator.preValidateCohortBatchUnit(
        context, this, action, actor, append, includeScheduled,
    )

    internal fun preValidateScheduledCohortBatch(batchActions: List<Action>, scenario: Scenario): SimulationError? =
        ScheduledCommandCapacityValidator.preValidateScheduledCohortBatch(context, this, batchActions, scenario)

    fun submit(action: Action, group: GroupMoveRequest?, cohortBatchToken: String? = null): ActionResult {
        if (context.isClosed) return ActionResult.Rejected(action.actionId, SimulationError("closed", "Simulation is closed"))
        if (action.world !== context.activeWorldOrNull) return reject(action, "stale-world", "Action belongs to a different world")
        if (!SimulationContext.isValidActionId(action.actionId)) return reject(action, "invalid-id", "Invalid action ID")
        if (!context.actionIds.add(action.actionId)) return reject(action, "duplicate-action", "Action ID has already been submitted")
        val currentScenario = checkNotNull(context.currentScenario)
        val actor = currentScenario.players.firstOrNull { it.playerId == action.actorPlayerId }
            ?: return reject(action, "unknown-actor", "Actor is not a declared player")
        matchRejection(action)?.let { return it }
        if (action is SurrenderAction) {
            if (!actor.control.isCommandCapable) {
                return reject(action, "actor-not-controlled", "Player has no active control")
            }
            if (!context.matchRules.canPlayerSurrender(actor.playerId)) {
                return reject(action, "surrender-disabled", "Surrender is unavailable in Sandbox mode")
            }
            val scheduledStep = action.atStep
            if (scheduledStep != null) {
                if (scheduledStep < 0 || (context.hasAdvanced && scheduledStep <= context.stepIndex)) {
                    return reject(action, "past-step", "Scheduled action must belong to a future step")
                }
                context.scheduledActions += action
                return ActionResult.Accepted(action.actionId, queuedForStep = scheduledStep)
            }
            return applyAction(action, group = null)
        }
        if (action is ScriptButtonAction) {
            if (!actor.control.isCommandCapable) return reject(action, "actor-not-controlled", "Player has no active control")
            if (action.atStep < 0 || context.hasAdvanced && action.atStep <= context.stepIndex) {
                return reject(action, "past-step", "Button activation must be scheduled")
            }
            ButtonDisplayState.error(context, action, action.atStep)?.let { return reject(action, it, it) }
            context.scheduledActions += action
            return ActionResult.Accepted(action.actionId, queuedForStep = action.atStep)
        }
        if (action is ReleaseRallyAction) {
            if (!actor.control.isCommandCapable) {
                return reject(action, "actor-not-controlled", "Player has no active control")
            }
            val scheduledStep = action.atStep
            if (scheduledStep != null) {
                if (scheduledStep < 0 || (context.hasAdvanced && scheduledStep <= context.stepIndex)) {
                    return reject(action, "past-step", "Scheduled action must belong to a future step")
                }
                context.scheduledActions += action
                return ActionResult.Accepted(action.actionId, queuedForStep = scheduledStep)
            }
            return applyAction(action, group = null)
        }
        if (blueprintCommands.isPlayerBlueprintAction(action)) {
            if (!actor.control.isCommandCapable) {
                return reject(action, "actor-not-controlled", "Player has no active control")
            }
            blueprintCommands.validateEnvelope(action)?.let { return reject(action, it.code, it.message) }
            val scheduledStep = action.atStep
            if (scheduledStep != null) {
                if (scheduledStep < 0 || (context.hasAdvanced && scheduledStep <= context.stepIndex)) {
                    return reject(action, "past-step", "Scheduled action must belong to a future step")
                }
                context.scheduledActions += action
                return ActionResult.Accepted(action.actionId, queuedForStep = scheduledStep)
            }
            return applyAction(action, group = null)
        }
        val unit = when (val access = resolveCommandActor(action, actor)) {
            is CommandActor.Available -> access.unit
            is CommandActor.Denied -> return reject(action, access.error.code, access.error.message)
        }
        if (!ScheduledCommandCapacityValidator.isUnitCommandActive(unit)) {
            return reject(action, "inactive-unit", "Unit is not active")
        }
        if (PlayableZoneRuntime.isUnitDormant(unit, context.units, currentScenario.map)) {
            return reject(action, "unit-dormant-zone", "Unit is dormant inside a locked playable zone")
        }
        if (unit.carriedBy != null) return reject(action, "unit-unavailable", "Unit is not available")
        action.movementDenial(unit)?.let { return reject(action, it.code, it.message) }
        if (action.requiresMobileActor() && unit.definition.movement.type == MovementType.NONE) {
            return reject(action, "immobile-unit", "Unit cannot move")
        }
        val mapWidth = currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth
        val mapHeight = currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight
        if (action is MoveAction || action is AttackMoveAction) {
            val pt = if (action is MoveAction) action.target else (action as AttackMoveAction).target
            val heading = if (action is MoveAction) action.formationTargetHeading else (action as AttackMoveAction).formationTargetHeading
            val append = if (action is MoveAction) action.append else (action as AttackMoveAction).append
            if (!pt.x.isFinite() || !pt.y.isFinite()) {
                return reject(action, "invalid-target", "Target coordinates must be finite")
            }
            if (!MapBounds.contains(mapWidth, mapHeight, pt, 0.0)) {
                return reject(action, "invalid-target", "Target is outside the map")
            }
            if (!PlayableZoneRuntime.isPositionPlayable(pt, currentScenario.map)) {
                return reject(action, "target-outside-playable-zone", "Target is outside the playable zone")
            }
            if (heading != null && !heading.isFinite()) {
                return reject(action, "invalid-heading", "Formation target heading must be finite")
            }
            if (UnitLocomotion.movement(unit).moveSpeed <= 0.0) {
                return reject(action, "immobile-unit", "Unit cannot move")
            }
            if (append && ScheduledCommandCapacityValidator.projectedQueueDepth(
                    unit, action.atStep, context.currentStepState.scheduledActions,
                ) >= ScheduledCommandCapacityValidator.MAX_ACTIVE_TASK_QUEUE
            ) {
                return reject(action, "queue-full", "Task queue is full")
            }
        }
        val groupClick = when (action) {
            is MoveAction -> action.target
            is AttackMoveAction -> action.target
            is PatrolAction -> action.target
            is RallyWaitAction -> action.target
            else -> null
        }
        val groupTargetMatches = group != null && groupClick != null && (
            group.click == groupClick ||
                group.formationSlotsByUnit[action.unitId] == groupClick
            )
        if (group != null && (
                !groupTargetMatches ||
                    group.world !== context.world ||
                    group.completedStep != context.stepIndex.takeIf { context.hasAdvanced } ||
                    group.actor != action.actorPlayerId ||
                    action.unitId !in group.members
                )
        ) {
            return reject(action, "stale-group-move", "Selection move no longer belongs to this action")
        }
        if (action is PatrolAction) {
            if (!action.target.x.isFinite() || !action.target.y.isFinite()) {
                return reject(action, "invalid-target", "Target coordinates must be finite")
            }
            if (!PlayableZoneRuntime.isPositionPlayable(action.target, currentScenario.map)) {
                return reject(action, "target-outside-playable-zone", "Patrol target is outside the playable zone")
            }
            if (action.formationTargetHeading != null && !action.formationTargetHeading.isFinite()) {
                return reject(action, "invalid-heading", "Formation target heading must be finite")
            }
            if (action.append && ScheduledCommandCapacityValidator.projectedQueueDepth(
                    unit, action.atStep, context.currentStepState.scheduledActions,
                ) >= ScheduledCommandCapacityValidator.MAX_ACTIVE_TASK_QUEUE
            ) {
                return reject(action, "queue-full", "Task queue is full")
            }
        }
        if (action is RallyWaitAction) {
            if (!action.target.x.isFinite() || !action.target.y.isFinite() ||
                !MapBounds.contains(mapWidth, mapHeight, action.target, 0.0)
            ) {
                return reject(action, "invalid-target", "Rally target must be finite and within the map")
            }
            if (!PlayableZoneRuntime.isPositionPlayable(action.target, currentScenario.map)) {
                return reject(action, "target-outside-playable-zone", "Rally target is outside the playable zone")
            }
            if (UnitLocomotion.movement(unit).moveSpeed <= 0.0) {
                return reject(action, "immobile-unit", "Unit cannot move")
            }
            if (action.timeoutSteps != null && action.timeoutSteps <= 0L) {
                return reject(action, "invalid-rally-timeout", "Rally timeout must be positive")
            }
            if (action.append && ScheduledCommandCapacityValidator.projectedQueueDepth(
                    unit, action.atStep, context.currentStepState.scheduledActions,
                ) >= ScheduledCommandCapacityValidator.MAX_ACTIVE_TASK_QUEUE
            ) {
                return reject(action, "queue-full", "Task queue is full")
            }
        }
        if (action is GuardAction) {
            validateGuard(action, unit, currentScenario, mapWidth, mapHeight)?.let {
                return reject(action, it.code, it.message)
            }
        }
        if (action is UnloadAction && action.target != null) {
            if (!action.unloading || !action.target.x.isFinite() || !action.target.y.isFinite() ||
                !MapBounds.contains(mapWidth, mapHeight, action.target, 0.0)
            ) {
                return reject(action, "invalid-target", "Unload target must be finite and within the map")
            }
            if (!PlayableZoneRuntime.isPositionPlayable(action.target, currentScenario.map)) {
                return reject(action, "target-outside-playable-zone", "Unload target is outside the playable zone")
            }
            if (unit.definition.movement.type == MovementType.NONE || UnitLocomotion.movement(unit).moveSpeed <= 0.0) {
                return reject(action, "immobile-unit", "Unit cannot move")
            }
        }
        if (action is AttackAction) validateAttack(action, unit)?.let {
            return reject(action, it.code, it.message)
        }
        action.movementDenial(unit)?.let { return reject(action, it.code, it.message) }
        BuildingWork.validateEnvelope(action)?.let { return reject(action, it.code, it.message) }
        val scheduledStep = action.atStep
        if (scheduledStep != null) {
            if (scheduledStep < 0 || (context.hasAdvanced && scheduledStep <= context.stepIndex)) {
                return reject(action, "past-step", "Scheduled action must belong to a future step")
            }
            context.scheduledActions += action
            if (group != null) {
                context.currentStepState.scheduledActionGroups[action] = group
            }
            if (cohortBatchToken != null) {
                context.currentStepState.scheduledActionBatchTokens[action] = cohortBatchToken
            }
            return ActionResult.Accepted(action.actionId, queuedForStep = scheduledStep)
        }
        return applyAction(action, group = group, cohortBatchToken = cohortBatchToken)
    }

    internal fun resolveCommandActor(action: Action, actor: Player): CommandActor {
        fun denied(code: String, message: String) = CommandActor.Denied(SimulationError(code, message))
        fun unavailable() = denied("unit-unavailable", "Unit is not available")
        val input = checkNotNull(context.currentScenario)
        val prefix = when {
            action.unitId.startsWith(SimulationContext.PRODUCED_UNIT_PREFIX) && MatchRuleEngine.productionNamespaceEnabled(input) ->
                SimulationContext.PRODUCED_UNIT_PREFIX
            action.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && MatchRuleEngine.constructionNamespaceEnabled(input) ->
                SimulationContext.CONSTRUCTED_UNIT_PREFIX
            else -> null
        }
        if (prefix != null) {
            // The fixed 32-hex suffix delimits owner IDs even when the owner itself contains ':'.
            val separator = action.unitId.length - 33
            if (separator <= prefix.length || action.unitId[separator] != ':') return unavailable()
            val nonce = action.unitId.substring(separator + 1)
            if (nonce.any { it !in '0'..'9' && it !in 'a'..'f' }) return unavailable()
            val owner = action.unitId.substring(prefix.length, separator)
            if (input.players.none { it.playerId == owner }) return unavailable()
            if (action is SelectAction) {
                val unit = context.units[action.unitId]?.takeIf {
                    context.matchRules.isVisibleTo(actor.playerId, it.position, it.nativeTransportPlacement)
                } ?: return unavailable()
                return CommandActor.Available(unit)
            }
            // Before lookup, a controller-less seat may only address its own namespace.
            if (!actor.control.isCommandCapable) return if (owner != actor.playerId) unavailable()
                else denied("actor-not-controlled", "Player has no local control")
            val unit = context.units[action.unitId]?.takeIf { it.ownerPlayerId == actor.playerId && it.definition.rules?.noOrders != true }
                ?: return unavailable()
            return CommandActor.Available(unit)
        }
        val unit = context.units[action.unitId] ?: return denied("unknown-unit", "Unknown unit '${action.unitId}'")
        if (action !is SelectAction && unit.definition.rules?.noOrders == true) return unavailable()
        if (action !is SelectAction && unit.ownerPlayerId != actor.playerId)
            return denied("not-owner", "Player '${action.actorPlayerId}' does not own '${action.unitId}'")
        if (action !is SelectAction && !actor.control.isCommandCapable)
            return denied("actor-not-controlled", "Player has no local control")
        if (action is SelectAction && !context.matchRules.isVisibleTo(actor.playerId, unit.position, unit.nativeTransportPlacement))
            return denied("not-visible", "Unit is outside the player's current vision")
        return CommandActor.Available(unit)
    }

    internal fun isFriendly(firstOwner: String, secondOwner: String, players: List<Player>): Boolean {
        if (firstOwner == secondOwner) return true
        val teamA = players.firstOrNull { it.playerId == firstOwner }?.teamId
        val teamB = players.firstOrNull { it.playerId == secondOwner }?.teamId
        return teamA != null && teamA == teamB
    }

    internal fun validateGuard(
        action: GuardAction,
        actor: MutableUnit,
        input: Scenario,
        mapWidth: Double,
        mapHeight: Double,
    ): SimulationError? {
        if (UnitLocomotion.movement(actor).moveSpeed <= 0.0 || actor.definition.movement.type == MovementType.NONE) {
            return SimulationError("immobile-unit", "Unit cannot move")
        }
        if ((action.target != null) == (action.targetUnitId != null)) {
            return SimulationError("invalid-guard-target", "Guard requires either a friendly unit or a ground point")
        }
        val pt = action.target
        if (pt != null) {
            if (!pt.x.isFinite() || !pt.y.isFinite() || !MapBounds.contains(mapWidth, mapHeight, pt, 0.0)) {
                return SimulationError("invalid-target", "Guard target must be finite and within the map")
            }
            if (!PlayableZoneRuntime.isPositionPlayable(pt, input.map)) {
                return SimulationError("target-outside-playable-zone", "Guard target is outside the playable zone")
            }
            return null
        }
        val wardId = checkNotNull(action.targetUnitId)
        if (wardId.isBlank() || wardId == actor.unitId) {
            return SimulationError("invalid-guard-target", "Unit cannot guard itself")
        }
        val ward = context.units[wardId]?.takeIf {
            it.alive && !it.reclaimed && it.carriedBy == null && it.attachment == null &&
                context.matchRules.isVisibleTo(action.actorPlayerId, it.position, it.nativeTransportPlacement)
        }
        if (ward == null || !isFriendly(actor.ownerPlayerId, ward.ownerPlayerId, input.players)) {
            return SimulationError("invalid-guard-target", "Guard target must be a visible friendly unit")
        }
        return null
    }

    internal fun validateAttack(action: AttackAction, attacker: MutableUnit): SimulationError? {
        if (attacker.definition.combat == null && attacker.attachmentIds.values.none { cid ->
                context.units[cid]?.let { it.alive && it.definition.combat != null && BuildingWork.isReady(it) } == true
            }
        ) return SimulationError("cannot-attack", "Unit cannot attack")
        val input = checkNotNull(context.currentScenario)
        val team = CombatTargetQuery.teamId(attacker, input.players)
        val target = context.units[action.targetUnitId]?.takeIf {
            it.alive &&
                !PlayableZoneRuntime.isUnitDormant(it, context.units, input.map) &&
                context.matchRules.isVisibleTo(action.actorPlayerId, it.position, it.nativeTransportPlacement)
        }
        val enemy = target != null && target.ownerPlayerId != attacker.ownerPlayerId &&
            (team == null || CombatTargetQuery.teamId(target, input.players) != team)
        return if (target == null || !enemy || target.health == null || !CombatTargetQuery.canAttackAirCategory(attacker, target, input.map, context.currentStepState.slots, manual = true)) {
            SimulationError("invalid-attack-target", "Attack target is not available")
        } else null
    }

    fun applyAction(
        action: Action,
        executionStep: Long? = null,
        group: GroupMoveRequest? = null,
        cohortBatchToken: String? = null,
    ): ActionResult {
        val currentScenario = checkNotNull(context.currentScenario)
        val actor = currentScenario.players.firstOrNull { it.playerId == action.actorPlayerId }
            ?: return reject(action, "unknown-actor", "Actor is not a declared player")
        matchRejection(action)?.let { return it }
        if (action is SurrenderAction) {
            if (!actor.control.isCommandCapable) {
                return reject(action, "actor-not-controlled", "Player has no active control")
            }
            if (!context.matchRules.canPlayerSurrender(actor.playerId)) {
                return reject(action, "surrender-disabled", "Surrender is unavailable in Sandbox mode")
            }
            if (executionStep == null) {
                context.materializeRetainedSnapshotsBeforeInPlaceMutation()
            }
            val surrenderEvents = context.matchRules.surrenderPlayer(
                playerId = actor.playerId,
                executionStep = executionStep ?: context.stepIndex,
                executionTime = context.simulationTime,
                immediateBetweenSteps = executionStep == null,
            )
            val publishedSurrender = ActionResult.Accepted(action.actionId, surrenderEvents)
            context.pendingActionResults += publishedSurrender
            recordActionOwner(action, publishedSurrender)
            context.pendingEvents += publishedSurrender.events
            context.invalidateObservation()
            return publishedSurrender
        }
        if (action is ScriptButtonAction) {
            val error = ButtonDisplayState.execute(context, action, executionStep, actor.control.isCommandCapable)
            if (error != null) return reject(action, error, error)
            val accepted = ActionResult.Accepted(action.actionId)
            context.pendingActionResults += accepted
            recordActionOwner(action, accepted)
            context.invalidateObservation()
            return accepted
        }
        if (action is ReleaseRallyAction) {
            if (!actor.control.isCommandCapable) {
                return reject(action, "actor-not-controlled", "Player has no active control")
            }
            if (executionStep == null) {
                context.materializeRetainedSnapshotsBeforeInPlaceMutation()
            }
            val releasedRecord = context.currentStepState.cohortMissions.releaseRallyManually(actor.playerId, action.missionId)
                ?: return reject(action, "invalid-rally-mission", "Rally mission is not active for this player")
            context.currentStepState.pendingCohortMissionEvents += CohortMissionEvent(
                kind = CohortMissionEventKind.RALLY_RELEASE_REQUESTED,
                ownerPlayerId = actor.playerId,
                missionId = releasedRecord.missionId,
                stepIndex = executionStep ?: context.stepIndex,
                rallyTier = releasedRecord.rallyTier,
                releaseReason = RallyReleaseReason.RELEASED_MANUALLY,
            )
            val accepted = ActionResult.Accepted(action.actionId)
            context.pendingActionResults += accepted
            recordActionOwner(action, accepted)
            context.invalidateObservation()
            return accepted
        }
        if (blueprintCommands.isPlayerBlueprintAction(action)) {
            if (!actor.control.isCommandCapable) {
                return reject(action, "actor-not-controlled", "Player has no active control")
            }
            blueprintCommands.validateEnvelope(action)?.let { return reject(action, it.code, it.message) }
            if (executionStep == null) {
                context.materializeRetainedSnapshotsBeforeInPlaceMutation()
            }
            val bpResult = blueprintCommands.apply(action, actor, currentScenario, context.currentStepState)
            val accepted = when (bpResult) {
                is ActionResult.Accepted -> bpResult
                is ActionResult.Rejected -> return bpResult
            }
            context.pendingActionResults += accepted
            recordActionOwner(action, accepted)
            context.pendingEvents += accepted.events
            context.invalidateObservation()
            return accepted
        }
        val unit = when (val access = resolveCommandActor(action, actor)) {
            is CommandActor.Available -> access.unit
            is CommandActor.Denied -> return reject(action, access.error.code, access.error.message)
        }
        if (!ScheduledCommandCapacityValidator.isUnitCommandActive(unit)) {
            return reject(action, "inactive-unit", "Unit is not active")
        }
        if (PlayableZoneRuntime.isUnitDormant(unit, context.units, currentScenario.map)) {
            return reject(action, "unit-dormant-zone", "Unit is dormant inside a locked playable zone")
        }
        if (unit.carriedBy != null) return reject(action, "unit-unavailable", "Unit is not available")
        action.movementDenial(unit)?.let { return reject(action, it.code, it.message) }
        BuildingWork.validateEnvelope(action)?.let { return reject(action, it.code, it.message) }
        // Preserve snapshot isolation for any retained lazy Observation from the prior commit boundary
        // or between-step observe() calls before mutating StepState in place during an immediate action.
        if (executionStep == null) {
            context.materializeRetainedSnapshotsBeforeInPlaceMutation()
        }
        val stepState = context.currentStepState
        ModBuildOrders.check(context, currentScenario, unit, action)?.let { return reject(action, it.code, it.message) }
        val constructionQueueFull = constructionAppend(action) == true && unit.taskQueue.size == 29
        if (constructionAppend(action) == false) {
            // A safe, authorized ordinary construction/maintenance order clears first, even when its later capability check rejects it.
            // Scheduled orders arrive here only at execution; reservation never clears the current activity.
            stepState.movePlanning.cancel(unit.unitId)
            stepState.pendingFlowStart.remove(unit.unitId)
            clearQueuedTaskGroupsForUnit(unit, stepState)
            unit.taskQueue = UnitTaskQueue()
            unit.attackCommand = null
            unit.tacticalCombatTargetId = null
            unit.lastAttackPathAttemptStep = null
            unit.bomberApproach = null
            unit.cancelRoute(clearRequested = true)
            unit.constructionElapsed = 0f
            unit.constructionWorking = false
        }
        if (action.requiresMobileActor() && unit.definition.movement.type == MovementType.NONE) {
            return reject(action, "immobile-unit", "Unit cannot move")
        }
        if (action is BuildAction && stepState.dynamicRules.isBuildForbidden(actor.playerId, action.buildingTypeId)) {
            return reject(action, "build-forbidden", "Construction of '${action.buildingTypeId}' is forbidden by match rules")
        }
        if (action is ProduceAction && stepState.dynamicRules.isBuildForbidden(actor.playerId, action.productionTypeId)) {
            return reject(action, "build-forbidden", "Production of '${action.productionTypeId}' is forbidden by match rules")
        }
        if (action is UpgradeAction) {
            val targetType = unit.definition.upgrades?.actions?.firstOrNull { it.actionKey == action.upgradeId }?.targetTypeId
            if (targetType != null && stepState.dynamicRules.isBuildForbidden(actor.playerId, targetType)) {
                return reject(action, "build-forbidden", "Upgrade to '$targetType' is forbidden by match rules")
            }
        }
        val rawResult: ActionResult = when (action) {
            is SurrenderAction, is ScriptButtonAction, is ReleaseRallyAction, is PlaceBlueprintAction, is CancelBlueprintAction, is ExpediteBlueprintAction, is RebuildDestroyedAction, is EraseDestroyedRecordAction ->
                error("Player-level action is handled before unit resolution")
            is UnitAction -> applyUnitAction(action, unit, currentScenario, stepState, executionStep)
            is UnloadAction -> applyUnloadAction(action, unit, currentScenario, stepState)
            is LoadAction -> applyLoadAction(action, unit, stepState)
            is AmphibiousFlightAction, is SubmarineDepthAction -> applyMobilityAction(action, unit, currentScenario)
            is RepairUnitAction, is ReclaimUnitAction, is ResumeConstructionAction, is BuildAction, is CancelConstructionAction ->
                applyConstructionAction(action, unit, currentScenario)
            is UpgradeAction -> context.matchRules.applyUpgrade(action, unit, action.upgradeId, false)
            is CancelUpgradeAction -> context.matchRules.applyUpgrade(action, unit, action.upgradeId, true)
            is ProduceAction -> context.matchRules.applyProduction(action, unit, action.productionTypeId, action.unitNonce)
            is CancelProductionAction -> context.matchRules.applyProduction(action, unit, action.productionTypeId, null)
            is PatrolAction, is RallyWaitAction, is GuardAction, is AttackAction, is SelectAction, is StopAction, is HoldPositionAction, is MoveAction, is AttackMoveAction ->
                movementHandoff.applyTacticalOrMoveAction(action, unit, currentScenario, stepState, group, cohortBatchToken)
        }
        val result = when (rawResult) {
            is ActionResult.Accepted -> rawResult.also {
                if (unit.attachment != null && action.movesBody()) UnitAttachments.detachMoving(stepState, unit)
                ModBuildOrders.settle(stepState, currentScenario, unit, action)
            }
            is ActionResult.Rejected -> return rawResult
        }
        if (action is MoveAction || action is AttackMoveAction || action is PatrolAction || action is RallyWaitAction || action is GuardAction ||
            action is StopAction || action is BuildAction || action is RepairUnitAction ||
            action is ReclaimUnitAction || action is ResumeConstructionAction || action is LoadAction ||
            (action is UnloadAction && action.unloading && action.target != null)
        ) {
            unit.holdPosition = false
        }
        if (action is MoveAction || action is AttackMoveAction || action is PatrolAction || action is RallyWaitAction ||
            action is GuardAction || action is StopAction || action is HoldPositionAction || action is AttackAction ||
            action is BuildAction || action is RepairUnitAction || action is ReclaimUnitAction ||
            action is ResumeConstructionAction || action is LoadAction || action is UnloadAction
        ) {
            FormationHoldCoordinator.clearOnNewOrder(stepState.cohortMissions, unit.unitId)
        }
        if (unit.definition.builder != null) {
            if (action is StopAction || action is MoveAction || action is AttackMoveAction ||
                action is PatrolAction || action is GuardAction || action is HoldPositionAction
            ) {
                unit.autoRecruitCooldownUntilStep =
                    context.currentRecordingStepIndex + BlueprintWorkScheduler.MANUAL_WITHDRAW_COOLDOWN_STEPS
                unit.resetTouchdownYieldWait()
            } else if (action is BuildAction || action is ResumeConstructionAction || action is RepairUnitAction) {
                unit.autoRecruitCooldownUntilStep = -1L
                unit.resetTouchdownYieldWait()
            }
        }
        if (action is StopAction || action is HoldPositionAction || action is MoveAction || action is AttackMoveAction || action is AttackAction ||
            action is GuardAction && !action.append ||
            action is PatrolAction && !action.append ||
            (action is UnloadAction && action.unloading && action.target != null && !action.append)
        ) {
            unit.constructionElapsed = 0f
            unit.constructionWorking = false
        }
        stepState.modBus?.accepted(unit, action)
        stepState.landingOccupancy.update(unit)
        val publishedResult = if (constructionQueueFull)
            ActionResult.Accepted(result.actionId, result.events + Event("construction-queue-full", unit.unitId), result.queuedForStep)
        else result
        context.pendingActionResults += publishedResult
        recordActionOwner(action, publishedResult)
        context.pendingEvents += publishedResult.events
        context.invalidateObservation()
        return publishedResult
    }

    private fun applyUnitAction(
        action: UnitAction,
        unit: MutableUnit,
        currentScenario: Scenario,
        stepState: StepState,
        executionStep: Long?,
    ): ActionResult {
        val offset = unit.definition.attachmentLayout?.offsetActions?.get(action.actionName)
        if (offset != null) {
            UnitAttachments.adjustOffset(stepState, unit, action, offset, currentScenario.map)?.let {
                return reject(action, it.code, it.message)
            }
            context.matchRules.prepareAutomaticKnowledge()?.let(context.matchRules::commitAutomaticKnowledge)
            if (executionStep == null) {
                context.matchRules.prepareBuildings(context.automaticVisionSnapshots)?.let(context.matchRules::commitBuildings)
            }
            return ActionResult.Accepted(action.actionId, listOf(Event("unit-action-attachment-offset-changed", unit.unitId)))
        }
        if (action.actionName == "setRally" && unit.definition.production?.rallyEnabled == true) {
            if (!BuildingWork.isReady(unit)) return reject(action, "factory-under-construction", "Factory is under construction")
            val point = action.target
            if (action.cancelQueued == (point != null)) return reject(action, "invalid-rally-target", "Supply a rally point or clear it")
            val map = currentScenario.map
            if (point != null && !MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth, map.heightTiles.toDouble() * map.tileHeight, point, 0.0))
                return reject(action, "invalid-rally-target", "Rally point is outside the map")
            if (point != null && !PlayableZoneRuntime.isPositionPlayable(point, map))
                return reject(action, "target-outside-playable-zone", "Rally point is outside the playable zone")
            unit.factoryRally = point
            return ActionResult.Accepted(action.actionId, listOf(Event(if (point == null) "rally-cleared" else "rally-set", unit.unitId)))
        }
        if (!action.cancelQueued && action.target != null && !PlayableZoneRuntime.isPositionPlayable(action.target, currentScenario.map))
            return reject(action, "target-outside-playable-zone", "Target is outside the playable zone")
        if (action.actionName.startsWith("mount/")) return UnitAttachments.forward(stepState, currentScenario, unit, action) { child, request ->
            applyUnitAction(request, child, currentScenario, stepState, executionStep)
        } ?: reject(action, "mount-unavailable", "Module action unavailable")
        stepState.actionSet(unit, currentScenario)?.actions?.get(action.actionName)?.let { spec ->
            if (stepState.modBus?.request(stepState, currentScenario, unit, spec, action) != true)
                return reject(action, "mod-action-unavailable", "Action unavailable")
            return ActionResult.Accepted(action.actionId)
        }
        val error = if (unit.definition.attachmentLayout?.generic == false) {
            UnitAttachments.request(stepState, unit, action, currentScenario.map) { col, row ->
                context.isGroundTargetBlockedForPlayer(unit.ownerPlayerId, MovementType.HOVER, col, row)
            }
        } else if (unit.definition.nuclearSilo != null) {
            val ammo = unit.ordnance.ammo
            val change = NuclearOrdnance.request(
                unit, action.actionName, action.cancelQueued, checkNotNull(context.productionLedger),
                action.target, nukesEnabled = currentScenario.nukesEnabled, map = currentScenario.map,
            )
            stepState.scriptEdges?.ammunition(stepState, unit, ammo)
            context.productionLedger = change.ledger
            change.error
        } else context.matchRules.withUnitActionQueue(unit) {
            val change = CustomUnitActions.request(
                unit, action, stepState.actionClock, currentScenario,
                { movementType, col, row -> context.isGroundTargetBlockedForPlayer(unit.ownerPlayerId, movementType, col, row) },
                context.productionLedger, context.simulationTime,
            )
            context.productionLedger = change.ledger
            change.error
        }
        error?.let { return reject(action, it.code, it.message) }
        return ActionResult.Accepted(action.actionId, listOf(Event(if (action.cancelQueued) "unit-action-cancelled" else "unit-action-queued", unit.unitId)))
    }

    private fun applyUnloadAction(
        action: UnloadAction,
        unit: MutableUnit,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult {
        if (!BuildingWork.isReady(unit)) return reject(action, "inactive-unit", "Unfinished units cannot unload")
        val trState = unit.transportState ?: return reject(action, "not-carrier", "Unit has no transport capability")
        if (!action.unloading) {
            val hadQueuedUnload = unit.tasks.any { it.kind == UnitTaskKind.UNLOAD }
            if (hadQueuedUnload) {
                val wasHeadUnload = unit.headTask?.kind == UnitTaskKind.UNLOAD
                val filtered = unit.tasks.filterNot { it.kind == UnitTaskKind.UNLOAD }
                var rebuilt = UnitTaskQueue()
                for (t in filtered) rebuilt = rebuilt.append(t)
                unit.taskQueue = rebuilt
                if (wasHeadUnload) {
                    stepState.movePlanning.cancel(unit.unitId)
                    unit.cancelRoute(clearRequested = true)
                }
            }
            if (trState.unloading) {
                Transport.requestUnload(unit, false, currentScenario.map)?.let { return reject(action, it.code, it.message) }
            } else if (!hadQueuedUnload) {
                return reject(action, "not-unloading", "Carrier is not unloading")
            }
            return ActionResult.Accepted(action.actionId, listOf(Event("unload-cancelled", unit.unitId)))
        }
        if (action.target == null && (!action.append || unit.tasks.isEmpty())) {
            Transport.requestUnload(unit, true, currentScenario.map, Transport.permitsUnload(unit,stepState,currentScenario))?.let { return reject(action, it.code, it.message) }
            return ActionResult.Accepted(action.actionId, listOf(Event("unload-started", unit.unitId)))
        }
        val mapWidth = currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth
        val mapHeight = currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight
        if (action.target != null) {
            if (!action.target.x.isFinite() || !action.target.y.isFinite() ||
                !MapBounds.contains(mapWidth, mapHeight, action.target, 0.0)
            ) return reject(action, "invalid-target", "Unload target must be finite and within the map")
            if (!PlayableZoneRuntime.isPositionPlayable(action.target, currentScenario.map)) {
                return reject(action, "target-outside-playable-zone", "Unload target is outside the playable zone")
            }
            if (unit.definition.movement.type == MovementType.NONE || UnitLocomotion.movement(unit).moveSpeed <= 0.0)
                return reject(action, "immobile-unit", "Unit cannot move")
        }
        if (trState.passengerIds.isEmpty() && unit.tasks.none { it.kind == UnitTaskKind.LOAD_UP }) {
            return reject(action, "cannot-unload", "Carrier has no passengers to unload")
        }
        if (unit.definition.transport == TransportProfile.NAUTILUS_SUBMERGED &&
            unit.definition.movement.type != MovementType.HOVER
        ) {
            return reject(action, "cannot-unload", "This form retains its produced units")
        }
        if (!action.append || unit.tasks.isEmpty()) {
            stepState.movePlanning.cancel(unit.unitId)
            stepState.pendingFlowStart.remove(unit.unitId)
            unit.attackCommand = null
            unit.tacticalCombatTargetId = null
            unit.lastAttackPathAttemptStep = null
            unit.bomberApproach = null
            unit.cancelRoute()
        }
        if (!action.append) {
            clearQueuedTaskGroupsForUnit(unit, stepState)
            unit.taskQueue = UnitTaskQueue()
        }
        val unloadTask = UnitTask(UnitTaskKind.UNLOAD, action.actionId, target = action.target, atStep = action.atStep)
        val startedNow = if (action.target != null && unit.tasks.isEmpty() &&
            ScreenPlane.distanceSquared(unit.position, action.target) <= 24.0 * 24.0 &&
            Transport.requestUnload(unit, true, currentScenario.map, Transport.permitsUnload(unit,stepState,currentScenario)) == null
        ) {
            true
        } else {
            unit.taskQueue = unit.taskQueue.append(unloadTask)
            false
        }
        return ActionResult.Accepted(action.actionId, if (startedNow) listOf(Event("unload-started", unit.unitId)) else emptyList())
    }

    private fun applyLoadAction(action: LoadAction, unit: MutableUnit, stepState: StepState): ActionResult {
        val target = context.units[action.targetUnitId]?.takeIf {
            it.carriedBy == null && it.attachment == null && !it.reclaimed &&
                context.matchRules.isVisibleTo(action.actorPlayerId, it.position, it.nativeTransportPlacement)
        } ?: return reject(action, "target-unavailable", "Loading target is not available")
        if (action.append && unit.tasks.isNotEmpty()) {
            Transport.validateLoadAdmission(action, unit, target, context.units, queued = true)
                ?.let { return reject(action, it.code, it.message) }
            val loadKind = if (action.direction == LoadDirection.INTO) UnitTaskKind.LOAD_INTO else UnitTaskKind.LOAD_UP
            unit.taskQueue = unit.taskQueue.append(
                UnitTask(loadKind, action.actionId, targetUnitId = target.unitId, atStep = action.atStep),
            )
            return ActionResult.Accepted(action.actionId)
        }
        clearQueuedTaskGroupsForUnit(unit, stepState)
        val change = Transport.request(action, unit, target, context.units)
        change.error?.let { return reject(action, it.code, it.message) }
        unit.tacticalCombatTargetId = null
        unit.lastAttackPathAttemptStep = null
        unit.bomberApproach = null
        stepState.movePlanning.cancel(unit.unitId)
        stepState.pendingFlowStart.remove(unit.unitId)
        change.boardedUnitId?.let { id ->
            cancelBoardedMove(id)
            UnitAttachments.boarded(stepState, id, checkNotNull(context.currentScenario))
        }
        return ActionResult.Accepted(action.actionId, listOfNotNull(change.event))
    }

    private fun applyMobilityAction(action: Action, unit: MutableUnit, currentScenario: Scenario): ActionResult =
        when (action) {
            is AmphibiousFlightAction -> {
                val state = unit.amphibiousState
                    ?: return reject(action, "unsupported-amphibious-action", "Unit has no native amphibious flight capability")
                if (!BuildingWork.isReady(unit)) return reject(action, "inactive-unit", "Unfinished units cannot change flight intent")
                if (state.flyingIntent == action.flying)
                    return reject(action, "amphibious-state-unchanged", "Requested flight intent is already active")
                if (!action.flying && !AmphibiousJetMotion.overWater(unit, currentScenario.map))
                    return reject(action, "dive-requires-water", "Diving requires the current tile to be water")
                unit.amphibiousState = state.copy(flyingIntent = action.flying)
                ActionResult.Accepted(
                    action.actionId,
                    listOf(Event(if (action.flying) "amphibious-fly-requested" else "amphibious-dive-requested", unit.unitId)),
                )
            }
            is SubmarineDepthAction -> {
                val subProfile = SubmarineMotion.effectiveProfile(unit.definition)
                    ?: return reject(action, "unsupported-submarine-action", "Unit has no submarine depth capability")
                if (!BuildingWork.isReady(unit))
                    return reject(action, "inactive-unit", "Unfinished units cannot change depth intent")
                if (unit.submarineSurfaceIntent == action.surface)
                    return reject(action, "submarine-state-unchanged", "Requested depth intent is already active")
                if (!action.surface && subProfile.diveRequiresOverWater && !AmphibiousJetMotion.overWater(unit, currentScenario.map))
                    return reject(action, "dive-requires-water", "Diving requires the current tile to be water")
                unit.submarineSurfaceIntent = action.surface
                ActionResult.Accepted(
                    action.actionId,
                    listOf(Event(if (action.surface) "submarine-surface-requested" else "submarine-dive-requested", unit.unitId)),
                )
            }
            else -> error("Unexpected mobility action: $action")
        }

    private fun applyConstructionAction(action: Action, unit: MutableUnit, currentScenario: Scenario): ActionResult =
        when (action) {
            is RepairUnitAction, is ReclaimUnitAction, is ResumeConstructionAction -> {
                val targetId = when (action) {
                    is RepairUnitAction -> action.targetUnitId
                    is ReclaimUnitAction -> action.targetUnitId
                    is ResumeConstructionAction -> action.targetUnitId
                }
                if (context.units[targetId]?.attachment != null) return reject(action, "attached-unit", "Use the chassis slot actions")
                context.buildingWork.requestTarget(
                    action,
                    unit,
                    currentScenario,
                    context.units,
                    context.matchRules.visionFor(unit.ownerPlayerId), context.currentStepState.slots,
                )?.let { return reject(action, it.code, it.message) }
                ActionResult.Accepted(action.actionId)
            }
            is BuildAction -> {
                context.buildingWork.request(action, unit, currentScenario)?.let { return reject(action, it.code, it.message) }
                ActionResult.Accepted(action.actionId)
            }
            is CancelConstructionAction -> {
                if (unit.definition.building == null)
                    return reject(action, "cannot-cancel-construction", "Unit is not a building")
                if (BuildingWork.isReady(unit))
                    return reject(action, "construction-already-complete", "Completed buildings cannot cancel construction")
                val change = context.buildingWork.cancelSite(unit, context.units, currentScenario, context.productionLedger, context.ordinaryUpgrades)
                    ?: return reject(action, "cannot-cancel-construction", "Building construction cannot be cancelled")
                context.productionLedger = change.ledger
                context.currentStepState.releaseUnitSlot(unit)
                context.currentStepState.hasVisibilityMetadataUnits = true
                context.ordinaryUpgrades = change.upgrades
                val cargoIds = unit.transportState?.passengerIds
                Transport.onRemoved(unit, context.units, currentScenario.map)
                context.spatialIndex.remove(unit.unitId)
                if (cargoIds != null) {
                    for (cid in cargoIds) context.units[cid]?.let(context.spatialIndex::relocate)
                }
                context.missileTargets = context.missileTargets?.remove(unit.unitId)
                context.matchRules.prepareBuildings(context.automaticVisionSnapshots)?.let(context.matchRules::commitBuildings)
                    ?: context.buildingTerrain?.let { existing ->
                        context.buildingTerrain = BuildingTerrain.fromLive(
                            currentScenario.map,
                            PlayableZoneRuntime.activeUnitsForBuildingTerrain(currentScenario.map, context.units),
                            existing,
                        )
                    }
                ActionResult.Accepted(action.actionId, change.events)
            }
            else -> error("Unexpected construction action: $action")
        }

    internal fun activatePointMarchTask(
        unit: MutableUnit,
        task: UnitTask,
        currentScenario: Scenario,
        stepState: StepState,
        groupOverride: GroupMoveRequest? = stepState.queuedTaskGroups[task.actionId],
        emitOptimisticSteer: Boolean = true,
    ) = movementHandoff.activatePointMarchTask(unit, task, currentScenario, stepState, groupOverride, emitOptimisticSteer)

    internal fun clearQueuedTaskGroupsForUnit(unit: MutableUnit, stepState: StepState) =
        movementHandoff.clearQueuedTaskGroupsForUnit(unit, stepState)

    private fun matchRejection(action: Action): ActionResult.Rejected? {
        if (action !is SelectAction && context.matchRules.isMatchFinished) {
            return reject(action, "match-finished", "Match has already finished")
        }
        if (action !is SelectAction && context.matchRules.isPlayerEliminated(action.actorPlayerId)) {
            return reject(action, "player-eliminated", "Player has been eliminated")
        }
        return null
    }

    fun reject(action: Action, code: String, message: String): ActionResult.Rejected {
        val result = ActionResult.Rejected(action.actionId, SimulationError(code, message))
        context.pendingActionResults += result
        recordActionOwner(action, result)
        context.invalidateObservation()
        return result
    }

    private fun recordActionOwner(action: Action, result: ActionResult) {
        context.actionResultOwners[result] = action.actorPlayerId
        context.playerActionRevisions[action.actorPlayerId] = (context.playerActionRevisions[action.actorPlayerId] ?: 0L) + 1L
    }

    fun logicalRouteTarget(unit: MutableUnit, fallback: Position): Position =
        movementHandoff.logicalRouteTarget(unit, fallback)

    fun onMotionArrivalCompleted(unit: MutableUnit, completedMoveId: String?) =
        movementHandoff.onMotionArrivalCompleted(unit, completedMoveId)

    fun cancelBoardedMove(unitId: String) =
        movementHandoff.cancelBoardedMove(unitId)

    fun advanceUnitQueuedMoveHandoff(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        candidate: CandidateStep,
        loopTimers: LongArray?,
    ) = movementHandoff.advanceUnitQueuedMoveHandoff(unit, currentScenario, step, candidate, loopTimers)

    fun resumeProductionRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long) =
        movementHandoff.resumeProductionRoute(unit, map, executionStep)
}
