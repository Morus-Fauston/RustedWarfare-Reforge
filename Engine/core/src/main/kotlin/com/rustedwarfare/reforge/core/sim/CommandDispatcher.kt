package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.NautilusRules
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.navigation.*
import java.util.Collections

/**
 * One-shot [Action] authorization, queuing, application, and unit task-queue handoff dispatcher
 * (ENG-P024-001 / ADR-020). Continuous tactical execution lives in [TacticalTaskDriver];
 * sandbox setup injection lives in [SandboxCommandExecutor].
 */
internal class CommandDispatcher(private val context: SimulationContext) {
    private sealed interface CommandActor {
        data class Available(val unit: MutableUnit) : CommandActor
        data class Denied(val error: SimulationError) : CommandActor
    }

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
            it.unitId in requested && it.ownerPlayerId == actor && it.alive &&
                it.carriedBy == null && it.attachment == null && it.definition.movement.type != MovementType.NONE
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

    fun submit(action: Action, group: GroupMoveRequest?): ActionResult {
        if (context.isClosed) return ActionResult.Rejected(action.actionId, SimulationError("closed", "Simulation is closed"))
        if (action.world !== context.activeWorldOrNull) return reject(action, "stale-world", "Action belongs to a different world")
        if (!SimulationContext.isValidActionId(action.actionId)) return reject(action, "invalid-id", "Invalid action ID")
        if (!context.actionIds.add(action.actionId)) return reject(action, "duplicate-action", "Action ID has already been submitted")
        val currentScenario = checkNotNull(context.currentScenario)
        val actor = currentScenario.players.firstOrNull { it.playerId == action.actorPlayerId }
            ?: return reject(action, "unknown-actor", "Actor is not a declared player")
        if (action !is SelectAction && context.matchRules.isMatchFinished) {
            return reject(action, "match-finished", "Match has already finished")
        }
        if (action !is SelectAction && context.matchRules.isPlayerEliminated(actor.playerId)) {
            return reject(action, "player-eliminated", "Player has been eliminated")
        }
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
        if (isPlayerBlueprintAction(action)) {
            if (!actor.control.isCommandCapable) {
                return reject(action, "actor-not-controlled", "Player has no active control")
            }
            validatePlayerBlueprintEnvelope(action)?.let { return reject(action, it.code, it.message) }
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
        if (!unit.alive) return reject(action, "inactive-unit", "Unit is not active")
        if (unit.carriedBy != null) return reject(action, "unit-unavailable", "Unit is not available")
        if (unit.attachment != null) return reject(action, "attached-unit", "Use the chassis to control its slot")
        if ((action is MoveAction || action is AttackMoveAction || action is PatrolAction || action is GuardAction || action is HoldPositionAction) &&
            unit.definition.movement.type == MovementType.NONE
        ) {
            return reject(action, "immobile-unit", "Unit cannot move")
        }
        val mapWidth = currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth
        val mapHeight = currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight
        if (action is MoveAction || action is AttackMoveAction) {
            val pt = if (action is MoveAction) action.target else (action as AttackMoveAction).target
            if (!pt.x.isFinite() || !pt.y.isFinite()) {
                return reject(action, "invalid-target", "Target coordinates must be finite")
            }
            if (!MapBounds.contains(mapWidth, mapHeight, pt, 0.0)) {
                return reject(action, "invalid-target", "Target is outside the map")
            }
            if (UnitLocomotion.movement(unit).moveSpeed <= 0.0) {
                return reject(action, "immobile-unit", "Unit cannot move")
            }
        }
        val groupClick = when (action) {
            is MoveAction -> action.target
            is AttackMoveAction -> action.target
            else -> null
        }
        if (group != null && (
                groupClick == null ||
                    group.world !== context.world ||
                    group.completedStep != context.stepIndex.takeIf { context.hasAdvanced } ||
                    group.actor != action.actorPlayerId ||
                    group.click != groupClick ||
                    action.unitId !in group.members
                )
        ) {
            return reject(action, "stale-group-move", "Selection move no longer belongs to this action")
        }
        if (action is PatrolAction && (!action.target.x.isFinite() || !action.target.y.isFinite())) {
            return reject(action, "invalid-target", "Target coordinates must be finite")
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
            if (unit.definition.movement.type == MovementType.NONE || UnitLocomotion.movement(unit).moveSpeed <= 0.0) {
                return reject(action, "immobile-unit", "Unit cannot move")
            }
        }
        if (action is AttackAction) validateAttack(action, unit)?.let {
            return reject(action, it.code, it.message)
        }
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
            return ActionResult.Accepted(action.actionId, queuedForStep = scheduledStep)
        }
        return applyAction(action, group = group)
    }

    private fun resolveCommandActor(action: Action, actor: Player): CommandActor {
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
            if (owner != actor.playerId) return unavailable()
            if (!actor.control.isCommandCapable) return denied("actor-not-controlled", "Player has no local control")
            val unit = context.units[action.unitId]?.takeIf { it.ownerPlayerId == actor.playerId } ?: return unavailable()
            return CommandActor.Available(unit)
        }
        val unit = context.units[action.unitId] ?: return denied("unknown-unit", "Unknown unit '${action.unitId}'")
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

    private fun validateGuard(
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

    private fun validateAttack(action: AttackAction, attacker: MutableUnit): SimulationError? {
        if (attacker.definition.combat == null && attacker.attachmentIds.values.none { cid ->
                context.units[cid]?.let { it.alive && it.definition.combat != null && BuildingWork.isReady(it) } == true
            }
        ) return SimulationError("cannot-attack", "Unit cannot attack")
        val input = checkNotNull(context.currentScenario)
        val team = CombatTargetQuery.teamId(attacker, input.players)
        val target = context.units[action.targetUnitId]?.takeIf {
            it.alive && context.matchRules.isVisibleTo(action.actorPlayerId, it.position, it.nativeTransportPlacement)
        }
        val enemy = target != null && target.ownerPlayerId != attacker.ownerPlayerId &&
            (team == null || CombatTargetQuery.teamId(target, input.players) != team)
        return if (target == null || !enemy || target.health == null || !CombatTargetQuery.canAttackAirCategory(attacker, target, input.map)) {
            SimulationError("invalid-attack-target", "Attack target is not available")
        } else null
    }

    fun applyAction(action: Action, executionStep: Long? = null, group: GroupMoveRequest? = null): ActionResult {
        val currentScenario = checkNotNull(context.currentScenario)
        val actor = currentScenario.players.firstOrNull { it.playerId == action.actorPlayerId }
            ?: return reject(action, "unknown-actor", "Actor is not a declared player")
        if (action !is SelectAction && context.matchRules.isMatchFinished) {
            return reject(action, "match-finished", "Match has already finished")
        }
        if (action !is SelectAction && context.matchRules.isPlayerEliminated(actor.playerId)) {
            return reject(action, "player-eliminated", "Player has been eliminated")
        }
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
        if (isPlayerBlueprintAction(action)) {
            if (!actor.control.isCommandCapable) {
                return reject(action, "actor-not-controlled", "Player has no active control")
            }
            validatePlayerBlueprintEnvelope(action)?.let { return reject(action, it.code, it.message) }
            if (executionStep == null) {
                context.materializeRetainedSnapshotsBeforeInPlaceMutation()
            }
            val bpResult = applyPlayerBlueprintAction(action, actor, currentScenario, context.currentStepState)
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
        if (!unit.alive) return reject(action, "inactive-unit", "Unit is not active")
        if (unit.carriedBy != null) return reject(action, "unit-unavailable", "Unit is not available")
        BuildingWork.validateEnvelope(action)?.let { return reject(action, it.code, it.message) }
        // Preserve snapshot isolation for any retained lazy Observation from the prior commit boundary
        // or between-step observe() calls before mutating StepState in place during an immediate action.
        if (executionStep == null) {
            context.materializeRetainedSnapshotsBeforeInPlaceMutation()
        }
        val stepState = context.currentStepState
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
        if ((action is MoveAction || action is AttackMoveAction || action is PatrolAction || action is GuardAction || action is HoldPositionAction) &&
            unit.definition.movement.type == MovementType.NONE
        ) {
            return reject(action, "immobile-unit", "Unit cannot move")
        }
        val rawResult: ActionResult = when (action) {
            is SurrenderAction, is PlaceBlueprintAction, is CancelBlueprintAction, is ExpediteBlueprintAction, is RebuildDestroyedAction ->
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
            is PatrolAction, is GuardAction, is AttackAction, is SelectAction, is StopAction, is HoldPositionAction, is MoveAction, is AttackMoveAction ->
                applyTacticalOrMoveAction(action, unit, currentScenario, stepState, group)
        }
        val result = when (rawResult) {
            is ActionResult.Accepted -> rawResult
            is ActionResult.Rejected -> return rawResult
        }
        if (action is MoveAction || action is AttackMoveAction || action is PatrolAction || action is GuardAction ||
            action is StopAction || action is BuildAction || action is RepairUnitAction ||
            action is ReclaimUnitAction || action is ResumeConstructionAction || action is LoadAction ||
            (action is UnloadAction && action.unloading && action.target != null)
        ) {
            unit.holdPosition = false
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
            if (point != null && !MapBounds.contains(
                    map.widthTiles.toDouble() * map.tileWidth,
                    map.heightTiles.toDouble() * map.tileHeight,
                    point,
                    0.0,
                )
            ) return reject(action, "invalid-rally-target", "Rally point is outside the map")
            unit.factoryRally = point
            return ActionResult.Accepted(action.actionId, listOf(Event(if (point == null) "rally-cleared" else "rally-set", unit.unitId)))
        }
        val error = if (unit.definition.attachmentLayout != null) {
            UnitAttachments.request(
                stepState,
                unit,
                action,
                currentScenario.map,
            ) { col, row ->
                context.isGroundTargetBlockedForPlayer(unit.ownerPlayerId, MovementType.HOVER, col, row)
            }
        } else if (unit.definition.nuclearSilo != null) {
            val change = NuclearOrdnance.request(
                unit,
                action.actionName,
                action.cancelQueued,
                checkNotNull(context.productionLedger),
                action.target,
                nukesEnabled = currentScenario.nukesEnabled,
            )
            context.productionLedger = change.ledger
            change.error
        } else context.matchRules.withUnitActionQueue(unit) {
            val change = CustomUnitActions.request(
                unit,
                action,
                stepState.actionClock,
                currentScenario,
                { movementType, col, row ->
                    context.isGroundTargetBlockedForPlayer(unit.ownerPlayerId, movementType, col, row)
                },
                context.productionLedger,
                context.simulationTime,
            )
            context.productionLedger = change.ledger
            change.error
        }
        error?.let {
            return reject(action, it.code, it.message)
        }
        return ActionResult.Accepted(
            action.actionId,
            listOf(Event(if (action.cancelQueued) "unit-action-cancelled" else "unit-action-queued", unit.unitId)),
        )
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
            Transport.requestUnload(unit, true, currentScenario.map)?.let { return reject(action, it.code, it.message) }
            return ActionResult.Accepted(action.actionId, listOf(Event("unload-started", unit.unitId)))
        }
        val mapWidth = currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth
        val mapHeight = currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight
        if (action.target != null) {
            if (!action.target.x.isFinite() || !action.target.y.isFinite() ||
                !MapBounds.contains(mapWidth, mapHeight, action.target, 0.0)
            ) return reject(action, "invalid-target", "Unload target must be finite and within the map")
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
            Transport.requestUnload(unit, true, currentScenario.map) == null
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
            context.units[id]?.let(context.spatialIndex::relocate)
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
                    context.matchRules.visionFor(unit.ownerPlayerId),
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
                context.currentStepState.hasVisibilityMetadataUnits = true
                context.productionLedger = change.ledger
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
                        context.buildingTerrain = BuildingTerrain.fromLive(currentScenario.map, context.units.values, existing)
                    }
                ActionResult.Accepted(action.actionId, change.events)
            }
            else -> error("Unexpected construction action: $action")
        }

    private fun applyTacticalOrMoveAction(
        action: Action,
        unit: MutableUnit,
        currentScenario: Scenario,
        stepState: StepState,
        group: GroupMoveRequest?,
    ): ActionResult =
        when (action) {
            is PatrolAction -> {
                if (!action.target.x.isFinite() || !action.target.y.isFinite())
                    return reject(action, "invalid-target", "Target coordinates must be finite")
                val task = UnitTask(
                    UnitTaskKind.PATROL,
                    action.actionId,
                    action.target,
                    atStep = action.atStep,
                    cohortEscort = action.cohortEscort,
                )
                if (!action.append || unit.tasks.isEmpty()) {
                    if (!action.append) clearQueuedTaskGroupsForUnit(unit, stepState)
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    unit.attackCommand = null
                    unit.tacticalCombatTargetId = null
                    unit.lastAttackPathAttemptStep = null
                    unit.bomberApproach = null
                    unit.cancelRoute()
                }
                unit.taskQueue = (if (action.append) unit.taskQueue else UnitTaskQueue()).append(task)
                ActionResult.Accepted(action.actionId)
            }
            is GuardAction -> {
                val mapW = currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth
                val mapH = currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight
                validateGuard(action, unit, currentScenario, mapW, mapH)?.let { return reject(action, it.code, it.message) }
                val task = UnitTask(
                    kind = UnitTaskKind.GUARD,
                    actionId = action.actionId,
                    target = action.target,
                    targetUnitId = action.targetUnitId,
                    atStep = action.atStep,
                    cohortEscort = action.cohortEscort,
                )
                if (!action.append || unit.tasks.isEmpty()) {
                    if (!action.append) clearQueuedTaskGroupsForUnit(unit, stepState)
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    unit.attackCommand = null
                    unit.tacticalCombatTargetId = null
                    unit.lastAttackPathAttemptStep = null
                    unit.bomberApproach = null
                    unit.cancelRoute()
                }
                unit.taskQueue = (if (action.append) unit.taskQueue else UnitTaskQueue()).append(task)
                ActionResult.Accepted(action.actionId)
            }
            is AttackAction -> {
                validateAttack(action, unit)?.let { return reject(action, it.code, it.message) }
                if (action.append && unit.tasks.isNotEmpty()) {
                    val task = UnitTask(
                        UnitTaskKind.ATTACK,
                        action.actionId,
                        targetUnitId = action.targetUnitId,
                        atStep = action.atStep,
                        queuedPendingStart = true,
                    )
                    unit.taskQueue = unit.taskQueue.append(task)
                    ActionResult.Accepted(action.actionId)
                } else {
                    clearQueuedTaskGroupsForUnit(unit, stepState)
                    val task = UnitTask(UnitTaskKind.ATTACK, action.actionId, targetUnitId = action.targetUnitId, atStep = action.atStep)
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    unit.cancelRoute()
                    unit.taskQueue = UnitTaskQueue().append(task)
                    unit.attackCommand = ManualAttackCommand(action.targetUnitId, action.actionId, action.atStep)
                    unit.tacticalCombatTargetId = null
                    unit.bomberApproach = null
                    unit.lastAttackPathAttemptStep = null
                    ActionResult.Accepted(action.actionId, listOf(Event("attack-started", unit.unitId)))
                }
            }
            is SelectAction -> {
                if (!context.matchRules.isVisibleTo(action.actorPlayerId, unit.position, unit.nativeTransportPlacement))
                    return reject(action, "not-visible", "Unit is outside the player's current vision")
                ActionResult.Accepted(action.actionId)
            }
            is StopAction -> {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                clearQueuedTaskGroupsForUnit(unit, stepState)
                unit.attackCommand = null
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                unit.bomberApproach = null
                unit.taskQueue = UnitTaskQueue()
                unit.clearWeaponTargets()
                unit.cancelRoute(clearRequested = true)
                ActionResult.Accepted(action.actionId, listOf(Event("movement-cancelled", unit.unitId)))
            }
            is HoldPositionAction -> {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                clearQueuedTaskGroupsForUnit(unit, stepState)
                unit.attackCommand = null
                unit.tacticalCombatTargetId = null
                unit.lastAttackPathAttemptStep = null
                unit.bomberApproach = null
                unit.taskQueue = UnitTaskQueue()
                unit.cancelRoute(clearRequested = true)
                unit.holdPosition = true
                ActionResult.Accepted(action.actionId, listOf(Event("hold-position-enabled", unit.unitId)))
            }
            is MoveAction, is AttackMoveAction -> {
                val target = if (action is MoveAction) action.target else (action as AttackMoveAction).target
                val append = if (action is MoveAction) action.append else (action as AttackMoveAction).append
                val cohortEscort = if (action is MoveAction) action.cohortEscort else (action as AttackMoveAction).cohortEscort
                val kind = if (action is MoveAction) UnitTaskKind.MOVE else UnitTaskKind.ATTACK_MOVE
                if (!target.x.isFinite() || !target.y.isFinite()) {
                    return reject(action, "invalid-target", "Target coordinates must be finite")
                }
                if (!MapBounds.contains(
                        currentScenario.map.widthTiles.toDouble() * currentScenario.map.tileWidth,
                        currentScenario.map.heightTiles.toDouble() * currentScenario.map.tileHeight,
                        target,
                        0.0,
                    )
                ) return reject(action, "invalid-target", "Target is outside the map")
                if (UnitLocomotion.movement(unit).moveSpeed <= 0.0)
                    return reject(action, "immobile-unit", "Unit cannot move")
                val isQueuedAppend = append && unit.tasks.isNotEmpty()
                val task = UnitTask(
                    kind = kind,
                    actionId = action.actionId,
                    target = target,
                    atStep = action.atStep,
                    cohortEscort = cohortEscort,
                    queuedPendingStart = isQueuedAppend,
                )
                if (isQueuedAppend) {
                    if (group != null) stepState.queuedTaskGroups[task.actionId] = group
                    unit.taskQueue = unit.taskQueue.append(task)
                } else {
                    clearQueuedTaskGroupsForUnit(unit, stepState)
                    if (group != null && kind == UnitTaskKind.ATTACK_MOVE) {
                        stepState.queuedTaskGroups[task.actionId] = group
                    }
                    unit.taskQueue = UnitTaskQueue().append(task)
                    activatePointMarchTask(unit, task, currentScenario, stepState, groupOverride = group, emitOptimisticSteer = true)
                }
                ActionResult.Accepted(action.actionId)
            }
            else -> error("Unexpected tactical/move action: $action")
        }

    internal fun activatePointMarchTask(
        unit: MutableUnit,
        task: UnitTask,
        currentScenario: Scenario,
        stepState: StepState,
        groupOverride: GroupMoveRequest? = stepState.queuedTaskGroups[task.actionId],
        emitOptimisticSteer: Boolean = true,
    ) {
        val target = checkNotNull(task.target)
        unit.attackCommand = null
        unit.tacticalCombatTargetId = null
        unit.lastAttackPathAttemptStep = null
        unit.bomberApproach = null
        unit.amphibiousState?.takeIf { it.terrainPausedMove }?.let {
            unit.amphibiousState = it.copy(terrainPausedMove = false)
        }
        unit.pauseRoute()
        unit.updateNavigation { it.withMoveArrival(null) }
        val optMovement = UnitLocomotion.movement(unit)
        val optShape = unit.definition.movementCollision
        if (emitOptimisticSteer && optMovement.type != MovementType.NONE && unit.birthRemaining <= 0f &&
            (optShape is MovementCollisionShape.Circle || unit.definition.hardCoreCollision is MovementCollisionShape.Circle)
        ) {
            val dx = target.x - unit.position.x
            val dy = target.y - unit.position.y
            val dist = kotlin.math.hypot(dx, dy)
            if (dist > 1e-4) {
                val optMap = currentScenario.map
                val startCol = MapBounds.cell(unit.position.x, optMap.tileWidth, optMap.widthTiles)
                val startRow = MapBounds.cell(unit.position.y, optMap.tileHeight, optMap.heightTiles)
                val goalCol = MapBounds.cell(target.x, optMap.tileWidth, optMap.widthTiles)
                val goalRow = MapBounds.cell(target.y, optMap.tileHeight, optMap.heightTiles)
                val sharedOptTerrain = if (optMovement.type == MovementType.AIR) null
                else context.sharedFlowTerrainFor(unit.ownerPlayerId, optMap, optMovement.type)
                val targetReachable = if (sharedOptTerrain == null) true
                else if (sharedOptTerrain.isCellConnected(startCol, startRow, goalCol, goalRow)) true
                else if (context.buildingKnowledge[unit.ownerPlayerId]?.cells?.isNotEmpty() == true) {
                    val unitOptTerrain = context.planningTerrainFor(unit, optMap)
                    unitOptTerrain !== sharedOptTerrain && unitOptTerrain.isCellConnected(startCol, startRow, goalCol, goalRow)
                } else false
                if (targetReachable) {
                    val probeDist = minOf(dist, minOf(optMap.tileWidth, optMap.tileHeight).toDouble())
                    val probe = Position(unit.position.x + dx / dist * probeDist, unit.position.y + dy / dist * probeDist)
                    if (sharedOptTerrain == null ||
                        PlanningSegmentClearance.allows(context.planningTerrainFor(unit, optMap), unit.position, probe, context.routeRadius(unit))
                    ) {
                        unit.updateNavigation { it.withOptimisticSteerTarget(target) }
                    }
                }
            }
        }
        stepState.pendingFlowStart.remove(unit.unitId)
        val group = groupOverride
        val effectiveMode = when {
            group != null && group.traversalMode == TraversalMode.COHORT_ESCORT -> TraversalMode.COHORT_ESCORT
            task.cohortEscort -> TraversalMode.COHORT_ESCORT
            else -> TraversalMode.INDEPENDENT
        }
        val syntheticMove = MoveAction(
            actionId = task.actionId,
            actorPlayerId = unit.ownerPlayerId,
            unitId = unit.unitId,
            target = target,
            world = context.world,
            atStep = task.atStep,
            cohortEscort = effectiveMode == TraversalMode.COHORT_ESCORT,
        )
        val flowDirectEligible = context.trafficSeparationEnabled &&
            group != null &&
            group.flowFieldEligible &&
            unit.birthRemaining <= 0f &&
            optMovement.type != MovementType.AIR &&
            optMovement.type != MovementType.NONE
        if (flowDirectEligible) {
            val mType = optMovement.type
            val ownTerrainR = maxOf(1.0, ChunkedFlowFieldAdapter.flowPassabilityRadius(unit, currentScenario.map.tileWidth, currentScenario.map.tileHeight))
            val sharedEscortR = if (effectiveMode == TraversalMode.COHORT_ESCORT) {
                group.sharedCorridorRadiusByMovement[mType]
            } else null
            val terrainR = if (sharedEscortR != null) maxOf(ownTerrainR, sharedEscortR) else ownTerrainR
            val maxGroupR = maxOf(
                terrainR,
                group.maxRadiusByMovement[mType] ?: terrainR,
            )
            val terrain = context.sharedFlowTerrainFor(unit.ownerPlayerId, currentScenario.map, mType)
            val uCol = MapBounds.cell(unit.position.x, currentScenario.map.tileWidth, currentScenario.map.widthTiles)
            val uRow = MapBounds.cell(unit.position.y, currentScenario.map.tileHeight, currentScenario.map.heightTiles)
            val gCol = MapBounds.cell(group.click.x, currentScenario.map.tileWidth, currentScenario.map.widthTiles)
            val gRow = MapBounds.cell(group.click.y, currentScenario.map.tileHeight, currentScenario.map.heightTiles)
            val isSlenderNonInPlace = isSlenderNonInPlaceHull(unit)
            val rectInOpenWater = !isSlenderNonInPlace ||
                terrain.clearanceField().clearanceRings(uCol, uRow) >= ChunkedFlowFieldAdapter.clearanceBandFor(terrain, terrainR)
            val srcComp = stepState.flowFields.resolveSourceComponent(terrain, terrainR, gCol, gRow, uCol, uRow)
            val flowField = if (rectInOpenWater) stepState.flowFields.ensureFieldForGroup(
                ownerId = unit.ownerPlayerId,
                movementType = mType,
                unitRadius = terrainR,
                maxGroupRadius = maxGroupR,
                terrain = terrain,
                goalWorld = group.click,
                stepIndex = context.stepIndex,
                sourceComponentId = srcComp,
            ) else null
            if (flowField != null && context.pathDiagnostics != null && stepState.flowFields.consumeInitialDiagnostic(flowField)) {
                context.pathDiagnostics?.add(
                    PathSearchSample(
                        task.actionId,
                        unit.unitId,
                        task.atStep,
                        context.knowledgeStores != null && context.knowledgeRules?.pathSource == PathInformationSource.PLAYER_KNOWLEDGE,
                        PathSearchOutcome.FOUND,
                        0L, 0L, 1L, 0L, 0L, 0L, 0L, 0L, 0L, 1,
                        reason = PathSearchReason.USER_MOVE,
                        executionStep = context.stepIndex,
                        searchTarget = flowField.effectiveGoalWorld,
                        searchStart = unit.position,
                    ),
                )
            }
            val existingLanding = unit.landingMember?.takeIf { it.group === group && !it.parked }
            unit.updateNavigation {
                it.withLandingMember(existingLanding ?: LandingMember(group))
                    .withMotionContract(MotionContract.sharedCluster(group.click, traversalMode = effectiveMode))
            }
            val goalBlocked = terrain.isBlocked(gCol, gRow)
            val immobilePocket = srcComp != 0 &&
                stepState.flowFields.isSingleCellImmobilePocket(terrain, terrainR, uCol, uRow)
            if (flowField == null || (goalBlocked && srcComp == 0) || immobilePocket) {
                stepState.movePlanning.enqueue(syntheticMove, selectionSize = group.members.size)
            } else {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.add(unit.unitId)
            }
        } else if (group != null && unit.birthRemaining <= 0f && optMovement.type != MovementType.AIR) {
            val existingLanding = unit.landingMember?.takeIf { it.group === group && !it.parked }
            unit.updateNavigation {
                it.withLandingMember(existingLanding ?: LandingMember(group))
                    .withMotionContract(MotionContract.sharedCluster(group.click, traversalMode = effectiveMode))
            }
            stepState.movePlanning.enqueue(syntheticMove, selectionSize = group.members.size)
        } else if (group != null && effectiveMode == TraversalMode.COHORT_ESCORT && unit.birthRemaining <= 0f && optMovement.type == MovementType.AIR) {
            val existingLanding = unit.landingMember?.takeIf { it.group === group && !it.parked }
            unit.updateNavigation {
                it.withLandingMember(existingLanding ?: LandingMember(group))
                    .withMotionContract(MotionContract.pointMove(target, traversalMode = TraversalMode.COHORT_ESCORT))
            }
            stepState.movePlanning.enqueue(syntheticMove, selectionSize = 1)
        } else {
            unit.updateNavigation { it.withMotionContract(MotionContract.pointMove(target, traversalMode = effectiveMode)) }
            stepState.movePlanning.enqueue(syntheticMove, selectionSize = 1)
        }
    }

    private fun isSlenderNonInPlaceHull(unit: MutableUnit): Boolean =
        unit.definition.movementCollision is MovementCollisionShape.Rectangle &&
            (unit.definition.hardCoreCollision !is MovementCollisionShape.Circle ||
                unit.definition.movement.effectiveLinearThrottle)

    private fun clearQueuedTaskGroupsForUnit(unit: MutableUnit, stepState: StepState) {
        if (stepState.queuedTaskGroups.isEmpty() || unit.tasks.isEmpty()) return
        for (t in unit.tasks) {
            stepState.queuedTaskGroups.remove(t.actionId)
        }
    }

    private fun constructionAppend(action: Action): Boolean? = when (action) {
        is BuildAction -> action.append
        is RepairUnitAction -> action.append
        is ReclaimUnitAction -> action.append
        is ResumeConstructionAction -> action.append
        else -> null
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

    fun logicalRouteTarget(unit: MutableUnit, fallback: Position): Position {
        val task = unit.tasks.firstOrNull() ?: return fallback
        return when (task.kind) {
            UnitTaskKind.BUILD -> task.target ?: fallback
            UnitTaskKind.CONSTRUCT, UnitTaskKind.RECLAIM -> context.units[task.targetUnitId]?.position ?: fallback
            UnitTaskKind.ATTACK -> unit.attackCommand?.targetUnitId?.let { context.units[it]?.position } ?: fallback
            UnitTaskKind.ATTACK_MOVE -> unit.tacticalCombatTargetId?.let { context.units[it]?.position } ?: task.target ?: fallback
            UnitTaskKind.GUARD -> unit.tacticalCombatTargetId?.let { context.units[it]?.position }
                ?: task.targetUnitId?.let { context.units[it]?.position }
                ?: task.target
                ?: fallback
            UnitTaskKind.PATROL -> unit.primaryCombatTargetId?.let { context.units[it]?.position } ?: task.target ?: fallback
            UnitTaskKind.UNLOAD -> task.target ?: fallback
            else -> fallback
        }
    }

    fun onMotionArrivalCompleted(unit: MutableUnit, completedMoveId: String?) {
        val head = unit.tasks.firstOrNull() ?: return
        if (head.kind == UnitTaskKind.MOVE ||
            (head.kind == UnitTaskKind.ATTACK_MOVE && unit.tacticalCombatTargetId == null &&
                (completedMoveId == null || completedMoveId == head.actionId)) ||
            (completedMoveId != null && head.actionId == completedMoveId && head.motionContract?.goal?.completesOnCapture == true)
        ) {
            if (unit.definition.builder != null &&
                head.kind == UnitTaskKind.MOVE &&
                !head.factoryExit &&
                !head.actionId.startsWith("bp-yield:") &&
                unit.tasks.size == 1 &&
                unit.autoRecruitCooldownUntilStep >= 0L
            ) {
                unit.autoRecruitCooldownUntilStep = maxOf(
                    unit.autoRecruitCooldownUntilStep,
                    context.currentRecordingStepIndex + BlueprintWorkScheduler.MANUAL_WITHDRAW_COOLDOWN_STEPS,
                )
            }
            context.currentStepState.queuedTaskGroups.remove(head.actionId)
            unit.taskQueue = unit.taskQueue.pop()
        }
    }

    fun cancelBoardedMove(unitId: String) {
        val stepState = context.currentStepState
        val planning = stepState.movePlanning
        val removedFlow = stepState.pendingFlowStart.remove(unitId)
        if (!planning.pending(unitId) && !removedFlow) return
        planning.cancel(unitId)
        val passenger = context.units.getValue(unitId)
        if (passenger.tasks.firstOrNull()?.kind?.isPointMarch == true) passenger.taskQueue = passenger.taskQueue.pop()
    }

    fun advanceUnitQueuedMoveHandoff(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        candidate: CandidateStep,
        loopTimers: LongArray?,
    ) {
        val head = unit.headTask
        val nextTask = unit.secondTask
        if (head?.factoryExit == true &&
            nextTask != null && nextTask.kind.isPointMarch && nextTask.startsAfterFactoryExit &&
            unit.definition.movement.type != MovementType.NONE &&
            unit.birthRemaining == 0f &&
            hasClearedProducerFootprint(unit, currentScenario.map)
        ) {
            unit.taskQueue = unit.taskQueue.pop()
            val planT0 = if (loopTimers != null) System.nanoTime() else 0L
            startFactoryRallyHandoff(unit, nextTask, currentScenario.map, step.stepIndex, candidate)
            if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
            if (unit.headTask === nextTask && unit.moveTarget == null && !candidate.state.movePlanning.hasPendingTactical(unit.unitId)) {
                candidate.state.queuedTaskGroups.remove(nextTask.actionId)
                unit.taskQueue = unit.taskQueue.pop()
            }
        } else {
            if (unit.moveTarget == null && head?.factoryExit == true && unit.birthRemaining == 0f)
                unit.taskQueue = unit.taskQueue.pop()
            val queuedMove = unit.headTask?.takeIf {
                it.kind.isPointMarch && (it.kind != UnitTaskKind.ATTACK_MOVE || unit.tacticalCombatTargetId == null)
            }
            if (queuedMove != null &&
                unit.definition.movement.type != MovementType.NONE &&
                unit.moveTarget == null &&
                !candidate.state.movePlanning.pending(unit.unitId) &&
                unit.unitId !in candidate.state.pendingFlowStart
            ) {
                if (queuedMove.queuedPendingStart) {
                    val activated = queuedMove.copy(queuedPendingStart = false)
                    unit.taskQueue = unit.taskQueue.replaceHead(activated)
                    val savedGroup = if (activated.kind == UnitTaskKind.MOVE) {
                        candidate.state.queuedTaskGroups.remove(activated.actionId)
                    } else {
                        candidate.state.queuedTaskGroups[activated.actionId]
                    }
                    activatePointMarchTask(
                        unit,
                        activated,
                        currentScenario,
                        candidate.state,
                        groupOverride = savedGroup,
                        emitOptimisticSteer = true,
                    )
                } else if (
                    queuedMove.startsAfterFactoryExit && unit.birthRemaining == 0f ||
                    unit.definition.groundHeight != null ||
                    NautilusRules.supports(unit.definition)
                ) {
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    if (queuedMove.startsAfterFactoryExit) {
                        startFactoryRallyHandoff(unit, queuedMove, currentScenario.map, step.stepIndex, candidate)
                    } else {
                        val qTarget = checkNotNull(queuedMove.target)
                        val qMode = if (queuedMove.cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
                        val qContract = queuedMove.motionContract ?: MotionContract.pointMove(
                            target = qTarget,
                            allowShortReverse = !queuedMove.factoryExit,
                            gatheringTarget = if (queuedMove.factoryExit) null else qTarget,
                            traversalMode = qMode,
                        )
                        unit.updateNavigation {
                            it.bindCommandTarget(
                                target = qTarget,
                                originMoveId = queuedMove.actionId,
                                originAtStep = queuedMove.atStep,
                                contract = qContract,
                            )
                        }
                        resumeProductionRoute(unit, currentScenario.map, step.stepIndex)
                    }
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.headTask === queuedMove && unit.moveTarget == null && !candidate.state.movePlanning.hasPendingTactical(unit.unitId) && queuedMove.startsAfterFactoryExit) {
                        candidate.state.queuedTaskGroups.remove(queuedMove.actionId)
                        unit.taskQueue = unit.taskQueue.pop()
                    }
                }
            }
        }
    }

    private fun hasClearedProducerFootprint(unit: MutableUnit, map: MapDefinition): Boolean {
        if (unit.definition.movement.type == MovementType.AIR) return true
        val producerId = unit.productionOrigin?.producerId ?: return true
        val producer = context.units[producerId] ?: return true
        if (!producer.alive) return true
        return !BuildingOverlapEscape.overlapsProducerFootprint(map, context.buildingTerrain, unit, producer)
    }

    private fun factoryRallyGroupFor(
        state: StepState,
        producerKey: String,
        ownerPlayerId: String,
        rally: Position,
        movementType: MovementType,
        radius: Double,
    ): GroupMoveRequest {
        val existing = state.factoryRallyGroups[producerKey]
        if (existing != null && existing.actor == ownerPlayerId && existing.click == rally) {
            return existing
        }
        val maxRadii = mutableMapOf(movementType to radius)
        state.units[producerKey]?.definition?.production?.unitTypeIds?.forEach { typeId ->
            val def = context.currentScenario?.unitDefinitions?.get(typeId) ?: return@forEach
            val mt = def.movement.type
            val r = def.movementCollision.boundingRadius
            val prev = maxRadii[mt]
            if (prev == null || r > prev) maxRadii[mt] = r
        }
        val created = GroupMoveRequest(
            world = context.world,
            completedStep = state.stepIndex,
            actor = ownerPlayerId,
            click = rally,
            members = emptySet(),
            maxRadiusByMovement = maxRadii,
            dynamicCluster = true,
            noParkingCorridor = null,
        )
        state.factoryRallyGroups[producerKey] = created
        return created
    }

    private fun startFactoryRallyHandoff(
        unit: MutableUnit,
        rallyTask: UnitTask,
        map: MapDefinition,
        executionStep: Long,
        candidate: CandidateStep,
    ) {
        val rally = checkNotNull(rallyTask.target)
        val movement = UnitLocomotion.movement(unit)
        if (movement.type == MovementType.NONE) return
        if (movement.type == MovementType.AIR) {
            val airContract = MotionContract.pointMove(
                target = rally,
                allowShortReverse = false,
                allowAirRallyRing = true,
            )
            unit.updateNavigation {
                it.bindCommandTarget(
                    target = rally,
                    originMoveId = rallyTask.actionId,
                    originAtStep = rallyTask.atStep,
                    contract = airContract,
                    landingMember = null,
                )
            }
            unit.adoptRoute(
                listOf(rally),
                logicalRouteTarget(unit, rally),
                context.plannedKnowledgeRevision(unit),
                context.plannedBuildingRevision(unit),
            )
            return
        }
        val producerKey = unit.productionOrigin?.producerId ?: "${unit.ownerPlayerId}:rally"
        val terrainR = maxOf(1.0, ChunkedFlowFieldAdapter.flowPassabilityRadius(unit, map.tileWidth, map.tileHeight))
        val rallyGroup = factoryRallyGroupFor(
            state = candidate.state,
            producerKey = producerKey,
            ownerPlayerId = unit.ownerPlayerId,
            rally = rally,
            movementType = movement.type,
            radius = terrainR,
        )
        val terrain = context.planningTerrainFor(unit, map, movement.type)
        val uCol = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
        val uRow = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
        val gCol = MapBounds.cell(rally.x, map.tileWidth, map.widthTiles)
        val gRow = MapBounds.cell(rally.y, map.tileHeight, map.heightTiles)
        val isSlenderNonInPlace = isSlenderNonInPlaceHull(unit)
        val rectInOpenWater = !isSlenderNonInPlace ||
            terrain.clearanceField().clearanceRings(uCol, uRow) >= ChunkedFlowFieldAdapter.clearanceBandFor(terrain, terrainR)
        val srcComp = candidate.state.flowFields.resolveSourceComponent(terrain, terrainR, gCol, gRow, uCol, uRow)
        val maxGroupR = maxOf(terrainR, rallyGroup.maxRadiusByMovement[movement.type] ?: terrainR)
        val flowField = if (context.trafficSeparationEnabled && rectInOpenWater) {
            candidate.state.flowFields.ensureFieldForGroup(
                ownerId = unit.ownerPlayerId,
                movementType = movement.type,
                unitRadius = terrainR,
                maxGroupRadius = maxGroupR,
                terrain = terrain,
                goalWorld = rally,
                stepIndex = executionStep,
                sourceComponentId = srcComp,
            )
        } else null
        val goalBlocked = terrain.isBlocked(gCol, gRow)
        val immobilePocket = srcComp != 0 &&
            candidate.state.flowFields.isSingleCellImmobilePocket(terrain, terrainR, uCol, uRow)
        val rallyContract = MotionContract.sharedCluster(rally)
        if (flowField != null && !goalBlocked && srcComp == 0 && !immobilePocket) {
            val effectiveTarget = flowField.effectiveGoalWorld
            unit.updateNavigation {
                it.bindCommandTarget(
                    target = effectiveTarget,
                    originMoveId = rallyTask.actionId,
                    originAtStep = rallyTask.atStep,
                    contract = rallyContract,
                    landingMember = LandingMember(rallyGroup),
                )
            }
            unit.adoptRoute(
                listOf(effectiveTarget),
                logicalRouteTarget(unit, rally),
                context.plannedKnowledgeRevision(unit),
                context.plannedBuildingRevision(unit),
            )
            candidate.state.landingOccupancy.update(unit)
            return
        }
        unit.updateNavigation {
            it.bindCommandTarget(
                target = rally,
                originMoveId = rallyTask.actionId,
                originAtStep = rallyTask.atStep,
                contract = rallyContract,
                landingMember = LandingMember(rallyGroup),
            )
        }
        resumeProductionRoute(unit, map, executionStep)
        candidate.state.landingOccupancy.update(unit)
    }

    fun resumeProductionRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long) {
        val target = unit.moveTarget ?: return
        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = checkNotNull(unit.originMoveId),
            atStep = unit.originAtStep,
            target = target,
            reason = PathSearchReason.ROUTE_REPAIR,
            executionStep = executionStep,
            isRepair = true,
            mustCompleteInStep = map.widthTiles.toLong() * map.heightTiles.toLong() <= 16_384L,
        )
        if (unit.attackCommand != null) unit.lastAttackPathAttemptStep = executionStep
        when (res) {
            TacticalRouteResolution.Pending -> {
                if (!FactoryExit.isNativeSeaDeparture(unit)) {
                    // Clear pathPoints while suspended so updateUnit stays stationary until the route finishes,
                    // while preserving moveTarget/originMoveId/motionContract.
                    unit.updateNavigation { it.copy(pathPoints = emptyList()) }
                }
            }
            is TacticalRouteResolution.Unreachable -> {
                if (FactoryExit.isNativeSeaDeparture(unit)) return
                val head = unit.tasks.firstOrNull()
                val hk = head?.kind
                val isActivePointMarch = hk?.isPointMarch == true && unit.tacticalCombatTargetId == null
                val pauseAmphibious = isActivePointMarch && unit.amphibiousState != null
                unit.cancelRoute()
                if (isActivePointMarch && !pauseAmphibious && !head.factoryExit &&
                    (unit.tasks.size > 1 || hk == UnitTaskKind.ATTACK_MOVE)
                ) {
                    context.currentStepState.queuedTaskGroups.remove(head.actionId)
                    unit.taskQueue = unit.taskQueue.pop()
                }
                context.pendingEvents += Event("movement-cancelled", unit.unitId)
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            }
            is TacticalRouteResolution.Ready -> {
                unit.adoptRoute(
                    res.points,
                    logicalRouteTarget(unit, checkNotNull(unit.moveTarget)),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
        }
    }

    private fun isPlayerBlueprintAction(action: Action): Boolean =
        action is PlaceBlueprintAction ||
            action is CancelBlueprintAction ||
            action is ExpediteBlueprintAction ||
            action is RebuildDestroyedAction

    private fun validatePlayerBlueprintEnvelope(action: Action): SimulationError? = when (action) {
        is PlaceBlueprintAction -> {
            if (action.placements.isEmpty()) {
                SimulationError("empty-blueprint-batch", "At least one blueprint placement is required")
            } else if (action.placements.size > MAX_BLUEPRINTS_PER_ACTION) {
                SimulationError("blueprint-batch-too-large", "Blueprint batch exceeds maximum size $MAX_BLUEPRINTS_PER_ACTION")
            } else if (action.placements.any { !it.target.x.isFinite() || !it.target.y.isFinite() }) {
                SimulationError("invalid-target", "Blueprint target coordinates must be finite")
            } else {
                null
            }
        }
        is CancelBlueprintAction -> {
            val hasArea = action.areaMin != null || action.areaMax != null
            if (hasArea && (action.areaMin == null || action.areaMax == null ||
                    !action.areaMin.x.isFinite() || !action.areaMin.y.isFinite() ||
                    !action.areaMax.x.isFinite() || !action.areaMax.y.isFinite())
            ) {
                SimulationError("invalid-area", "Cancel area bounds must both be supplied and finite")
            } else if (action.blueprintIds.isEmpty() && !hasArea) {
                SimulationError("invalid-blueprint-cancel", "Supply blueprint IDs or a cancel area")
            } else {
                null
            }
        }
        is ExpediteBlueprintAction -> {
            if (action.blueprintId.isBlank()) {
                SimulationError("invalid-blueprint-id", "Blueprint ID must not be blank")
            } else if (action.builderUnitIds.isEmpty()) {
                SimulationError("no-eligible-builder", "At least one builder unit ID is required")
            } else {
                null
            }
        }
        is RebuildDestroyedAction -> {
            val hasArea = action.areaMin != null || action.areaMax != null
            if (hasArea && (action.areaMin == null || action.areaMax == null ||
                    !action.areaMin.x.isFinite() || !action.areaMin.y.isFinite() ||
                    !action.areaMax.x.isFinite() || !action.areaMax.y.isFinite())
            ) {
                SimulationError("invalid-area", "Rebuild area bounds must both be supplied and finite")
            } else if (action.recordIds.isEmpty() && !hasArea) {
                SimulationError("invalid-rebuild-request", "Supply destroyed record IDs or a rebuild area")
            } else {
                null
            }
        }
        else -> null
    }

    private fun collectOccupiedCellsForBlueprintValidation(
        ownerPlayerId: String,
        currentScenario: Scenario,
        stepState: StepState,
    ): MutableSet<Pair<Int, Int>> {
        val occupied = HashSet<Pair<Int, Int>>(64)
        val map = currentScenario.map
        val defs = currentScenario.unitDefinitions
        // 1. Currently visible live buildings (includes newly placed own sites before next buildingKnowledge commit)
        for (u in stepState.units.values) {
            if (!u.alive || u.carriedBy != null || u.attachment != null) continue
            if (u.definition.building == null) continue
            if (!context.matchRules.isVisibleTo(ownerPlayerId, u.position, u.nativeTransportPlacement)) continue
            occupied.addAll(ConstructionBlueprintPool.footprintCells(map, u.position, u.definition))
        }
        // 2. Existing own blueprints in the global pool
        for (bp in stepState.blueprintPool.forOwner(ownerPlayerId)) {
            val bpDef = defs[bp.desiredTypeId] ?: defs[bp.rootTypeId] ?: continue
            val bpRootDef = defs[bp.rootTypeId]
            occupied.addAll(ConstructionBlueprintPool.blueprintFootprintCells(map, bp.position, bpDef, bpRootDef))
        }
        // 3. Existing own queued BUILD tasks (legacy BuildAction or expedited blueprint tasks)
        for (u in stepState.units.values) {
            if (!u.alive || u.ownerPlayerId != ownerPlayerId || u.tasks.isEmpty()) continue
            for (t in u.tasks) {
                if (t.kind != UnitTaskKind.BUILD) continue
                val bType = t.buildingTypeId ?: continue
                val bDef = defs[bType] ?: continue
                if (bDef.building == null) continue
                val pos = t.snappedBuildPosition(defs) ?: t.target ?: continue
                occupied.addAll(ConstructionBlueprintPool.footprintCells(map, pos, bDef))
            }
        }
        return occupied
    }

    private fun applyPlayerBlueprintAction(
        action: Action,
        actor: Player,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult = when (action) {
        is PlaceBlueprintAction -> applyPlaceBlueprintAction(action, actor.playerId, currentScenario, stepState)
        is CancelBlueprintAction -> applyCancelBlueprintAction(action, actor.playerId, stepState)
        is ExpediteBlueprintAction -> applyExpediteBlueprintAction(action, actor.playerId, currentScenario, stepState)
        is RebuildDestroyedAction -> applyRebuildDestroyedAction(action, actor.playerId, currentScenario, stepState)
        else -> error("Unexpected player blueprint action: $action")
    }

    private fun applyPlaceBlueprintAction(
        action: PlaceBlueprintAction,
        ownerPlayerId: String,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult {
        val map = currentScenario.map
        val defs = currentScenario.unitDefinitions
        val knowledge = context.knowledgeStores?.get(ownerPlayerId)?.snapshot(context.world)
        val authorizedBuildings = context.buildingKnowledge[ownerPlayerId]
        val occupied = collectOccupiedCellsForBlueprintValidation(ownerPlayerId, currentScenario, stepState)
        val acceptedEntries = ArrayList<ValidatedBlueprintEntry>(action.placements.size)
        val acceptedCells = HashSet<Pair<Int, Int>>()
        var firstError: SimulationError? = null

        for (i in 0 until action.placements.size) {
            val req = action.placements[i]
            val def = defs[req.desiredTypeId]
            if (def == null || def.building == null) {
                if (firstError == null) firstError = SimulationError("invalid-blueprint-type", "Unknown or non-building type '${req.desiredTypeId}'")
                continue
            }
            if (def.nuclearSilo != null && !currentScenario.nukesEnabled) {
                if (firstError == null) firstError = SimulationError("nukes-disabled", "Nuclear silos are disabled in this match")
                continue
            }
            val chain = ConstructionBlueprintPool.deriveUpgradeChainFromRoot(req.desiredTypeId, defs)
            if (chain.isEmpty()) {
                if (firstError == null) firstError = SimulationError("invalid-blueprint-type", "Building '${req.desiredTypeId}' has no buildable predecessor")
                continue
            }
            val snapped = ConstructionPlacement.snap(req.target, def.building.anchor)
            val rootDef = defs[chain.first()]
            val invalid = ConstructionBlueprintPool.isKnownPlacementInvalid(map, snapped, def, knowledge, authorizedBuildings) ||
                (rootDef != null && rootDef !== def &&
                    ConstructionBlueprintPool.isKnownPlacementInvalid(map, snapped, rootDef, knowledge, authorizedBuildings))
            if (invalid) {
                if (firstError == null) firstError = SimulationError("blueprint-placement-blocked", "Blueprint location is blocked by known terrain or buildings")
                continue
            }
            val cells = ConstructionBlueprintPool.blueprintFootprintCells(map, snapped, def, rootDef)
            if (cells.isEmpty() || cells.any { it in occupied }) {
                if (firstError == null) firstError = SimulationError("blueprint-placement-blocked", "Blueprint overlaps an existing building or blueprint")
                continue
            }
            occupied.addAll(cells)
            acceptedCells.addAll(cells)
            acceptedEntries.add(
                ValidatedBlueprintEntry(
                    position = snapped,
                    desiredTypeId = req.desiredTypeId,
                    upgradeChainFromRoot = chain,
                    recruitmentScope = req.recruitmentScope,
                ),
            )
        }

        if (acceptedEntries.isEmpty()) {
            val err = firstError ?: SimulationError("blueprint-placement-blocked", "No blueprint placement was valid")
            return reject(action, err.code, err.message)
        }
        val (nextPool, created) = stepState.blueprintPool.addAll(
            ownerPlayerId = ownerPlayerId,
            entries = acceptedEntries,
            createdAtStep = context.currentRecordingStepIndex,
        )
        stepState.blueprintPool = nextPool
        if (stepState.destroyedBuildingLog.hasOwner(ownerPlayerId)) {
            stepState.destroyedBuildingLog = stepState.destroyedBuildingLog.removeOverlappingCells(
                ownerPlayerId,
                acceptedCells,
                map,
                defs,
            )
        }
        val events = created.map { Event("blueprint-placed", it.blueprintId) }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun applyCancelBlueprintAction(
        action: CancelBlueprintAction,
        ownerPlayerId: String,
        stepState: StepState,
    ): ActionResult {
        var pool = stepState.blueprintPool
        val removed = ArrayList<ConstructionBlueprint>()
        if (action.blueprintIds.isNotEmpty()) {
            val (next, byIdRemoved) = pool.removeByIds(ownerPlayerId, action.blueprintIds)
            pool = next
            removed.addAll(byIdRemoved)
        }
        if (action.areaMin != null && action.areaMax != null) {
            val (next, areaRemoved) = pool.removeInArea(
                ownerPlayerId,
                action.areaMin.x,
                action.areaMin.y,
                action.areaMax.x,
                action.areaMax.y,
            )
            pool = next
            removed.addAll(areaRemoved)
        }
        stepState.blueprintPool = pool
        if (removed.isNotEmpty()) {
            val removedIds = removed.mapTo(HashSet(removed.size * 2)) { it.blueprintId }
            context.clearBuilderBlueprintTasks(stepState, ownerPlayerId, removedIds)
        }
        val events = removed.map { Event("blueprint-cancelled", it.blueprintId) }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun applyExpediteBlueprintAction(
        action: ExpediteBlueprintAction,
        ownerPlayerId: String,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult {
        // ADR-015: Never reveal whether another player owns a blueprint ID (uniform unknown-blueprint rejection).
        val bp = stepState.blueprintPool.get(action.blueprintId)?.takeIf { it.ownerPlayerId == ownerPlayerId }
            ?: return reject(action, "unknown-blueprint", "Unknown blueprint '${action.blueprintId}'")
        val defs = currentScenario.unitDefinitions
        val usedNonces = stepState.buildingWork.nonces[ownerPlayerId].orEmpty()
        val assigned = ArrayList<Pair<MutableUnit, String>>()
        val seenBuilders = HashSet<String>(action.builderUnitIds.size * 2)
        for (builderId in action.builderUnitIds) {
            if (!seenBuilders.add(builderId)) continue
            val builder = stepState.units[builderId] ?: continue
            if (!builder.alive || builder.ownerPlayerId != ownerPlayerId ||
                builder.carriedBy != null || builder.attachment != null || !BuildingWork.isReady(builder)
            ) continue
            if (builder.definition.builder == null) continue
            var bestForm: String? = null
            for (ci in bp.upgradeChainFromRoot.lastIndex downTo 0) {
                val candidateType = bp.upgradeChainFromRoot[ci]
                val candidateDef = defs[candidateType] ?: continue
                if (builder.definition.canConstruct(candidateDef)) {
                    bestForm = candidateType
                    break
                }
            }
            if (bestForm != null) {
                assigned.add(builder to bestForm)
            }
        }
        if (assigned.isEmpty()) {
            return reject(action, "no-eligible-builder", "No eligible builder can construct blueprint '${action.blueprintId}'")
        }
        val assignedNonces = HashSet<String>(assigned.size * 2)
        val events = ArrayList<Event>(assigned.size + 1)
        var anyQueued = false
        for ((builder, buildTypeId) in assigned) {
            val queueFull = action.append && builder.taskQueue.size == 29
            val nonce = deterministicBlueprintNonce(bp.blueprintId, builder.unitId, action.actionId, usedNonces, assignedNonces)
            assignedNonces.add(nonce)
            if (!action.append || builder.tasks.isEmpty()) {
                stepState.movePlanning.cancel(builder.unitId)
                stepState.pendingFlowStart.remove(builder.unitId)
                if (!action.append) {
                    clearQueuedTaskGroupsForUnit(builder, stepState)
                    builder.taskQueue = UnitTaskQueue()
                }
                builder.attackCommand = null
                builder.tacticalCombatTargetId = null
                builder.lastAttackPathAttemptStep = null
                builder.bomberApproach = null
                builder.cancelRoute(clearRequested = true)
                builder.constructionElapsed = 0f
                builder.constructionWorking = false
            }
            builder.holdPosition = false
            builder.autoRecruitCooldownUntilStep = -1L
            builder.resetTouchdownYieldWait()
            builder.taskQueue = builder.taskQueue.append(
                UnitTask(
                    kind = UnitTaskKind.BUILD,
                    actionId = action.actionId,
                    target = bp.position,
                    atStep = action.atStep,
                    buildingTypeId = buildTypeId,
                    buildingNonce = nonce,
                    blueprintId = bp.blueprintId,
                ),
            )
            stepState.landingOccupancy.update(builder)
            if (queueFull) {
                events.add(Event("construction-queue-full", builder.unitId))
            } else {
                anyQueued = true
            }
        }
        if (anyQueued) {
            events.add(0, Event("blueprint-expedited", bp.blueprintId))
        }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun applyRebuildDestroyedAction(
        action: RebuildDestroyedAction,
        ownerPlayerId: String,
        currentScenario: Scenario,
        stepState: StepState,
    ): ActionResult {
        val ownWrecks = stepState.destroyedBuildingLog.forOwner(ownerPlayerId)
        if (ownWrecks.isEmpty()) {
            return reject(action, "rebuild-unavailable", "No destroyed building records are available")
        }
        val loX = if (action.areaMin != null && action.areaMax != null) minOf(action.areaMin.x, action.areaMax.x) else Double.NaN
        val hiX = if (action.areaMin != null && action.areaMax != null) maxOf(action.areaMin.x, action.areaMax.x) else Double.NaN
        val loY = if (action.areaMin != null && action.areaMax != null) minOf(action.areaMin.y, action.areaMax.y) else Double.NaN
        val hiY = if (action.areaMin != null && action.areaMax != null) maxOf(action.areaMin.y, action.areaMax.y) else Double.NaN
        val hasArea = action.areaMin != null && action.areaMax != null

        val matched = ArrayList<DestroyedBuildingRecord>()
        for (i in 0 until ownWrecks.size) {
            val rec = ownWrecks[i]
            val byId = rec.recordId in action.recordIds
            val byArea = hasArea && rec.position.x in loX..hiX && rec.position.y in loY..hiY
            if (byId || byArea) matched.add(rec)
        }
        if (matched.isEmpty()) {
            return reject(action, "rebuild-unavailable", "No matching destroyed buildings found")
        }

        val map = currentScenario.map
        val defs = currentScenario.unitDefinitions
        val knowledge = context.knowledgeStores?.get(ownerPlayerId)?.snapshot(context.world)
        val authorizedBuildings = context.buildingKnowledge[ownerPlayerId]
        val occupied = collectOccupiedCellsForBlueprintValidation(ownerPlayerId, currentScenario, stepState)
        val entries = ArrayList<ValidatedBlueprintEntry>(matched.size)
        val consumedRecordIds = HashSet<String>(matched.size * 2)

        for (i in 0 until matched.size) {
            val rec = matched[i]
            val fullChain = ConstructionBlueprintPool.deriveUpgradeChainFromRoot(rec.typeId, defs)
            if (fullChain.isEmpty()) continue
            val targetTypeId = if (action.forceBaseTier) fullChain.first() else rec.typeId
            val targetChain = if (action.forceBaseTier) listOf(fullChain.first()) else fullChain
            val def = defs[targetTypeId] ?: continue
            if (def.building == null) continue
            if (def.nuclearSilo != null && !currentScenario.nukesEnabled) continue
            val snapped = ConstructionPlacement.snap(rec.position, def.building.anchor)
            val rootDef = defs[targetChain.first()]
            val invalid = ConstructionBlueprintPool.isKnownPlacementInvalid(map, snapped, def, knowledge, authorizedBuildings) ||
                (rootDef != null && rootDef !== def &&
                    ConstructionBlueprintPool.isKnownPlacementInvalid(map, snapped, rootDef, knowledge, authorizedBuildings))
            if (invalid) continue
            val cells = ConstructionBlueprintPool.blueprintFootprintCells(map, snapped, def, rootDef)
            if (cells.isEmpty() || cells.any { it in occupied }) continue
            occupied.addAll(cells)
            consumedRecordIds.add(rec.recordId)
            entries.add(
                ValidatedBlueprintEntry(
                    position = snapped,
                    desiredTypeId = targetTypeId,
                    upgradeChainFromRoot = targetChain,
                    recruitmentScope = BlueprintRecruitmentScope.GLOBAL_PLAN,
                ),
            )
        }

        if (entries.isEmpty()) {
            return reject(action, "rebuild-unavailable", "No matched destroyed building can be legally rebuilt")
        }
        val (nextPool, created) = stepState.blueprintPool.addAll(
            ownerPlayerId = ownerPlayerId,
            entries = entries,
            createdAtStep = context.currentRecordingStepIndex,
        )
        stepState.blueprintPool = nextPool
        val (nextLog, _) = stepState.destroyedBuildingLog.removeByIds(ownerPlayerId, consumedRecordIds)
        stepState.destroyedBuildingLog = nextLog
        val events = created.map { Event("blueprint-placed", it.blueprintId) }
        return ActionResult.Accepted(action.actionId, events)
    }

    private fun deterministicBlueprintNonce(
        blueprintId: String,
        builderUnitId: String,
        actionId: String,
        usedNonces: Set<String>,
        batchNonces: Set<String>,
    ): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var salt = 0
        while (true) {
            md.reset()
            val seed = if (salt == 0) "$blueprintId|$builderUnitId|$actionId" else "$blueprintId|$builderUnitId|$actionId|$salt"
            val digest = md.digest(seed.toByteArray(Charsets.UTF_8))
            val chars = CharArray(32)
            for (i in 0 until 16) {
                val v = digest[i].toInt() and 0xFF
                chars[i * 2] = HEX_DIGITS[v ushr 4]
                chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
            }
            val candidate = String(chars)
            if (candidate !in usedNonces && candidate !in batchNonces) return candidate
            salt++
        }
    }

    private companion object {
        const val MAX_BLUEPRINTS_PER_ACTION: Int = 256
        val HEX_DIGITS: CharArray = "0123456789abcdef".toCharArray()
    }
}
