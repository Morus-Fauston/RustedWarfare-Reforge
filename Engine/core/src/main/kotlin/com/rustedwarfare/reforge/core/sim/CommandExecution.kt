package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MaintenanceProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MechKind
import com.rustedwarfare.reforge.core.content.ModularSpiderUtilityForms.ANTI_NUKE_AMMO_COST
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.NautilusRules
import com.rustedwarfare.reforge.core.content.NuclearSiloKind
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.navigation.*
import java.util.Collections

/**
 * Command authorization, action execution, unit task-queue / tactical route progression, and
 * sandbox setup command dispatch extracted from [SimulationContext] (ENG-P018-001 / ADR-017).
 * Owned by the Phase VIII pt2 main track (`ENG-P018-003..005`).
 */
internal class CommandExecution(private val context: SimulationContext) {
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
        val unit = when (val access = resolveCommandActor(action, actor)) {
            is CommandActor.Available -> access.unit
            is CommandActor.Denied -> return reject(action, access.error.code, access.error.message)
        }
        if (!unit.alive) return reject(action, "inactive-unit", "Unit is not active")
        if (unit.carriedBy != null) return reject(action, "unit-unavailable", "Unit is not available")
        if (unit.attachment != null) return reject(action, "attached-unit", "Use the chassis to control its slot")
        if ((action is MoveAction || action is AttackMoveAction || action is PatrolAction || action is GuardAction) &&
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

    private fun isFriendly(firstOwner: String, secondOwner: String, players: List<Player>): Boolean {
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

    private fun validateQueuedLoad(action: LoadAction, actor: MutableUnit, target: MutableUnit): SimulationError? {
        val carrier = if (action.direction == LoadDirection.INTO) target else actor
        val passenger = if (action.direction == LoadDirection.INTO) actor else target
        if (carrier.transportState == null) return SimulationError("not-carrier", "Target has no transport capability")
        val nautilus = carrier.definition.transport == TransportProfile.NAUTILUS_SUBMERGED
        val requiredMovement = carrier.definition.transportSettings?.passengerMovement
        if (nautilus && carrier.definition.movement.type != MovementType.HOVER) {
            return SimulationError("invalid-passenger", "Passenger does not meet this form's ordinary load requirements")
        }
        if (!carrier.alive || !passenger.alive || carrier.constructionProgress < 1f || passenger.constructionProgress < 1f ||
            carrier.carriedBy != null || passenger.carriedBy != null || carrier === passenger ||
            carrier.ownerPlayerId != passenger.ownerPlayerId || passenger.transportState != null ||
            passenger.definition.building != null ||
            (if (requiredMovement != null) UnitLocomotion.movement(passenger).type != requiredMovement
                else if (nautilus) passenger.definition.movement.type !in setOf(MovementType.WATER, MovementType.HOVER, MovementType.OVER_CLIFF_WATER)
                else passenger.definition.movement.type in setOf(MovementType.AIR, MovementType.WATER, MovementType.NONE))
        ) {
            return SimulationError("invalid-passenger", "Unit cannot board this carrier")
        }
        return null
    }

    private fun validateAttack(action: AttackAction, attacker: MutableUnit): SimulationError? {
        if (attacker.definition.combat == null && attacker.attachmentIds.values.none { cid ->
                context.units[cid]?.let { it.alive && it.definition.combat != null && BuildingWork.isReady(it) } == true
            }
        ) return SimulationError("cannot-attack", "Unit cannot attack")
        val input = checkNotNull(context.currentScenario)
        val team = input.players.single { it.playerId == attacker.ownerPlayerId }.teamId
        val target = context.units[action.targetUnitId]?.takeIf {
            it.alive && context.matchRules.isVisibleTo(action.actorPlayerId, it.position, it.nativeTransportPlacement)
        }
        val enemy = target != null && target.ownerPlayerId != attacker.ownerPlayerId &&
            (team == null || input.players.single { it.playerId == target.ownerPlayerId }.teamId != team)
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
            unit.bomberApproach = null
            unit.cancelRoute(clearRequested = true)
            unit.constructionElapsed = 0f
            unit.constructionWorking = false
        }
        if ((action is MoveAction || action is AttackMoveAction || action is PatrolAction || action is GuardAction) &&
            unit.definition.movement.type == MovementType.NONE
        ) {
            return reject(action, "immobile-unit", "Unit cannot move")
        }
        val result = when (action) {
            is SurrenderAction -> error("SurrenderAction is handled before unit resolution")
            is UnitAction -> {
                val offset = unit.definition.attachmentLayout?.offsetActions?.get(action.actionName)
                if (offset != null) {
                    UnitAttachments.adjustOffset(stepState, unit, action, offset, currentScenario.map)?.let {
                        return reject(action, it.code, it.message)
                    }
                    context.matchRules.prepareAutomaticKnowledge()?.let(context.matchRules::commitAutomaticKnowledge)
                    if (executionStep == null) {
                        context.matchRules.prepareBuildings(context.automaticVisionSnapshots)?.let(context.matchRules::commitBuildings)
                    }
                    ActionResult.Accepted(action.actionId, listOf(Event("unit-action-attachment-offset-changed", unit.unitId)))
                } else if (action.actionName == "setRally" && unit.definition.production?.rallyEnabled == true) {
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
                    ActionResult.Accepted(action.actionId, listOf(Event(if (point == null) "rally-cleared" else "rally-set", unit.unitId)))
                } else {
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
                    ActionResult.Accepted(
                        action.actionId,
                        listOf(Event(if (action.cancelQueued) "unit-action-cancelled" else "unit-action-queued", unit.unitId)),
                    )
                }
            }
            is UnloadAction -> {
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
                    ActionResult.Accepted(action.actionId, listOf(Event("unload-cancelled", unit.unitId)))
                } else if (action.target == null && (!action.append || unit.tasks.isEmpty())) {
                    Transport.requestUnload(unit, true, currentScenario.map)?.let { return reject(action, it.code, it.message) }
                    ActionResult.Accepted(action.actionId, listOf(Event("unload-started", unit.unitId)))
                } else {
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
                    ActionResult.Accepted(action.actionId, if (startedNow) listOf(Event("unload-started", unit.unitId)) else emptyList())
                }
            }
            is LoadAction -> {
                val target = context.units[action.targetUnitId]?.takeIf {
                    it.carriedBy == null && it.attachment == null && !it.reclaimed &&
                        context.matchRules.isVisibleTo(action.actorPlayerId, it.position, it.nativeTransportPlacement)
                } ?: return reject(action, "target-unavailable", "Loading target is not available")
                if (action.append && unit.tasks.isNotEmpty()) {
                    validateQueuedLoad(action, unit, target)?.let { return reject(action, it.code, it.message) }
                    val loadKind = if (action.direction == LoadDirection.INTO) UnitTaskKind.LOAD_INTO else UnitTaskKind.LOAD_UP
                    unit.taskQueue = unit.taskQueue.append(
                        UnitTask(loadKind, action.actionId, targetUnitId = target.unitId, atStep = action.atStep),
                    )
                    ActionResult.Accepted(action.actionId)
                } else {
                    clearQueuedTaskGroupsForUnit(unit, stepState)
                    val change = Transport.request(action, unit, target, context.units)
                    change.error?.let { return reject(action, it.code, it.message) }
                    unit.tacticalCombatTargetId = null
                    unit.bomberApproach = null
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    change.boardedUnitId?.let { id ->
                        cancelBoardedMove(id)
                        context.units[id]?.let(context.spatialIndex::relocate)
                    }
                    ActionResult.Accepted(action.actionId, listOfNotNull(change.event))
                }
            }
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
                    unit.bomberApproach = null
                    unit.cancelRoute()
                }
                unit.taskQueue = (if (action.append) unit.taskQueue else UnitTaskQueue()).append(task)
                ActionResult.Accepted(action.actionId)
            }
            is UpgradeAction -> when (val change = context.matchRules.applyUpgrade(action, unit, action.upgradeId, false)) {
                is ActionResult.Accepted -> change
                is ActionResult.Rejected -> return change
            }
            is CancelUpgradeAction -> when (val change = context.matchRules.applyUpgrade(action, unit, action.upgradeId, true)) {
                is ActionResult.Accepted -> change
                is ActionResult.Rejected -> return change
            }
            is ProduceAction -> when (val change = context.matchRules.applyProduction(action, unit, action.productionTypeId, action.unitNonce)) {
                is ActionResult.Accepted -> change
                is ActionResult.Rejected -> return change
            }
            is CancelProductionAction -> when (val change = context.matchRules.applyProduction(action, unit, action.productionTypeId, null)) {
                is ActionResult.Accepted -> change
                is ActionResult.Rejected -> return change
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
                unit.bomberApproach = null
                unit.taskQueue = UnitTaskQueue()
                unit.clearWeaponTargets()
                unit.cancelRoute(clearRequested = true)
                ActionResult.Accepted(action.actionId, listOf(Event("movement-cancelled", unit.unitId)))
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
        }
        if (action is StopAction || action is MoveAction || action is AttackMoveAction || action is AttackAction ||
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

    private fun activatePointMarchTask(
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
        unit.bomberApproach = null
        unit.amphibiousState?.takeIf { it.terrainPausedMove }?.let {
            unit.amphibiousState = it.copy(terrainPausedMove = false)
        }
        unit.pauseRoute()
        unit.updateNavigation { it.withMoveArrival(null) }
        val optMovement = UnitLocomotion.movement(unit)
        val optShape = unit.definition.movementCollision
        if (emitOptimisticSteer && optMovement.type != MovementType.NONE && unit.birthRemaining <= 0f &&
            optShape is MovementCollisionShape.Circle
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
            val isRectUnit = unit.definition.movementCollision is MovementCollisionShape.Rectangle
            val rectInOpenWater = !isRectUnit ||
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
        val isRectUnit = unit.definition.movementCollision is MovementCollisionShape.Rectangle
        val rectInOpenWater = !isRectUnit ||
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

    fun updatePatrolRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long, previousRequest: Boolean) {
        val enemy = context.combat.retainedPatrolTarget(unit)
        val task = unit.tasks.first()
        var target = checkNotNull(task.target)
        val multiple = unit.tasks.size > 1
        val capture = if (!previousRequest || context.combatFrame == 0 || context.combatFrame == 1)
            (if (multiple) 70.0 else 80.0) else 30.0
        val captureX = unit.position.x.toFloat() - target.x.toFloat()
        val captureY = unit.position.y.toFloat() - target.y.toFloat()
        if (captureX * captureX + captureY * captureY < capture.toFloat() * capture.toFloat()) {
            if (multiple) unit.taskQueue = unit.taskQueue.append(task).pop()
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            if (multiple || enemy == null) return
        }
        if (enemy != null) {
            val stopRange = UnitCombat.range(unit).toFloat() - 1f
            if (CombatTargetQuery.patrolDistanceSquared(unit, enemy) < stopRange * stopRange) {
                context.currentStepState.movePlanning.cancel(unit.unitId)
                unit.cancelRoute()
                return
            }
            target = enemy.position
        }
        unit.requestMovement(target)
        if (unit.moveTarget == target && unit.pathPoints.isNotEmpty()) return
        if (enemy != null && trySpliceMovingTargetTail(unit, map, target)) return
        if (unit.birthRemaining > 0f) {
            val fits = MapBounds.contains(
                map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight,
                target,
                context.routeRadius(unit),
            )
            if (!fits) {
                unit.cancelRoute()
            } else {
                val baseContract = task.motionContract
                    ?: if (enemy == null) MotionContract.patrolLeg(target) else MotionContract.pursuitPoint(target)
                val contract = if (task.cohortEscort) baseContract.copy(traversalMode = TraversalMode.COHORT_ESCORT) else baseContract
                unit.updateNavigation {
                    it.bindCommandTarget(target = target, originMoveId = task.actionId, originAtStep = task.atStep, contract = contract)
                }
                unit.adoptRoute(
                    listOf(target),
                    logicalRouteTarget(unit, target),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
            return
        }
        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = task.actionId,
            atStep = task.atStep,
            target = target,
            reason = if (enemy == null) PathSearchReason.USER_MOVE else PathSearchReason.ATTACK_PURSUIT,
            executionStep = executionStep,
            isRepair = false,
        )
        when (res) {
            TacticalRouteResolution.Pending -> Unit
            is TacticalRouteResolution.Unreachable -> unit.cancelRoute()
            is TacticalRouteResolution.Ready -> {
                val baseContract = task.motionContract
                    ?: if (enemy == null) MotionContract.patrolLeg(target) else MotionContract.pursuitPoint(target)
                val contract = if (task.cohortEscort) baseContract.copy(traversalMode = TraversalMode.COHORT_ESCORT) else baseContract
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = target,
                        originMoveId = task.actionId,
                        originAtStep = task.atStep,
                        contract = contract,
                    )
                }
                unit.adoptRoute(
                    res.points,
                    logicalRouteTarget(unit, target),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
        }
    }

    /**
     * O(1) tail line-of-sight splice + multi-leg cell hysteresis for moving combat targets (ENG-P017-005).
     */
    private fun trySpliceMovingTargetTail(
        unit: MutableUnit,
        map: MapDefinition,
        destination: Position,
        executionStep: Long = -1L,
        allowDetourHysteresis: Boolean = false,
        attackRange: Double = 0.0,
    ): Boolean {
        val routeEnd = unit.moveTarget ?: return false
        val pts = unit.pathPoints
        if (pts.isEmpty() || unit.birthRemaining > 0f) return false
        if (routeEnd == destination) return true

        val terrain = context.planningTerrainFor(unit, map)
        val radius = context.routeRadius(unit)
        val mapW = map.widthTiles.toDouble() * map.tileWidth
        val mapH = map.heightTiles.toDouble() * map.tileHeight
        if (MapBounds.contains(mapW, mapH, destination, radius) &&
            !PlanningCenterTerrain.intersects(terrain, destination, radius)
        ) {
            val anchor = if (pts.size >= 2) pts[pts.size - 2] else Transport.queryPosition(unit, map)
            val hull = HullRoute.forUnit(unit, map)
            val refHeading = if (pts.size >= 2) ScreenPlane.desired(anchor, pts.last()) else unit.heading
            val tailClear = if (hull == null) {
                PlanningSegmentClearance.allows(terrain, anchor, destination, radius)
            } else {
                hull.arrival(HullTerrainGrid.authorized(terrain), anchor, destination, refHeading) != null
            }
            if (tailClear && context.routeOccupancy(unit)?.allows(anchor, destination, refHeading, refHeading) != false) {
                unit.updateNavigation { it.spliceTailTarget(destination) }
                return true
            }
        }

        if (allowDetourHysteresis && pts.size >= 2) {
            val endCol = MapBounds.cell(routeEnd.x, map.tileWidth, map.widthTiles)
            val endRow = MapBounds.cell(routeEnd.y, map.tileHeight, map.heightTiles)
            val destCol = MapBounds.cell(destination.x, map.tileWidth, map.widthTiles)
            val destRow = MapBounds.cell(destination.y, map.tileHeight, map.heightTiles)
            if (endCol == destCol && endRow == destRow) {
                return true
            }
            val cellDelta = maxOf(kotlin.math.abs(endCol - destCol), kotlin.math.abs(endRow - destRow))
            val farThreshold = maxOf(attackRange + 80.0, 160.0)
            val lastAttempt = unit.lastAttackPathAttemptStep
            if (pts.size >= 3 &&
                cellDelta <= 2 &&
                ScreenPlane.distanceSquared(unit.position, destination) > farThreshold * farThreshold &&
                lastAttempt != null &&
                executionStep >= 0L &&
                executionStep - lastAttempt < 15L
            ) {
                return true
            }
        }
        return false
    }

    fun updateAttackRoute(unit: MutableUnit, map: MapDefinition, executionStep: Long) {
        var command = unit.attackCommand ?: return
        val weapon = UnitCombat.profile(unit) ?: return
        val input = checkNotNull(context.currentScenario)
        val vision = context.matchRules.visionFor(unit.ownerPlayerId)
        fun eligible(target: MutableUnit) =
            CombatTargetQuery.canEngageTarget(unit, target, input.players, input.map, vision)
        var target = context.units[command.targetUnitId]?.takeIf(::eligible)
        if (target == null) {
            target = CombatTargetQuery.nearestEnemy(
                unit,
                context.spatialIndex.queryAllLayersCenterBox(unit.position, UnitCombat.range(unit) + 1e-6),
                input.players,
                input.map,
                vision = vision,
            )
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            unit.bomberApproach = null
            if (target == null) {
                unit.attackCommand = null
                if (unit.tasks.firstOrNull()?.kind == UnitTaskKind.ATTACK) unit.taskQueue = unit.taskQueue.pop()
                context.pendingEvents += Event("attack-ended", unit.unitId)
                return
            }
            command = command.copy(targetUnitId = target.unitId)
            unit.attackCommand = command
            unit.tasks.firstOrNull()?.takeIf { it.kind == UnitTaskKind.ATTACK }?.let {
                unit.taskQueue = unit.taskQueue.replaceHead(it.copy(targetUnitId = target.unitId))
            }
            unit.lastAttackPathAttemptStep = null
        }
        if (unit.definition.movement.type == MovementType.NONE) {
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            return
        }
        val compositeRange = unit.definition.mech?.kind == MechKind.FOUR_LEGGED
        val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
        if (!bomber && ScreenPlane.distanceSquared(unit.position, target.position) < weapon.attackRange * weapon.attackRange &&
            (!compositeRange || NamedWeaponRuntime.inRange(unit, target, input.players, input.map))
        ) {
            context.currentStepState.movePlanning.cancel(unit.unitId)
            if (unit.moveTarget != null) unit.cancelRoute()
            return
        }
        val destination = if (bomber) FlightMotion.bomberAttackDestination(unit, target.position, map) else target.position
        unit.requestMovement(destination)
        val targetRange = if (bomber || target.definition.building == null) 0.0 else weapon.attackRange
        val routeEnd = unit.moveTarget
        val reusable = if (routeEnd != null && unit.pathPoints.isNotEmpty()) {
            if (unit.birthRemaining > 0f || bomber) {
                routeEnd == destination
            } else if (targetRange > 0.0) {
                ScreenPlane.distanceSquared(routeEnd, destination) < targetRange * targetRange &&
                    !PlanningCenterTerrain.intersects(context.planningTerrainFor(unit, map), routeEnd, context.routeRadius(unit))
            } else {
                trySpliceMovingTargetTail(
                    unit = unit,
                    map = map,
                    destination = destination,
                    executionStep = executionStep,
                    allowDetourHysteresis = true,
                    attackRange = weapon.attackRange,
                )
            }
        } else false
        if (reusable) return
        if (unit.lastAttackPathAttemptStep == executionStep && !context.currentStepState.movePlanning.hasPendingTactical(unit.unitId)) return

        if (unit.birthRemaining > 0f) {
            unit.lastAttackPathAttemptStep = executionStep
            val fits = MapBounds.contains(
                map.widthTiles.toDouble() * map.tileWidth,
                map.heightTiles.toDouble() * map.tileHeight,
                destination,
                context.routeRadius(unit),
            )
            if (!fits) {
                unit.cancelRoute()
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            } else {
                val headContract = unit.tasks.firstOrNull()?.motionContract ?: MotionContract.pursuitPoint(destination)
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = destination,
                        originMoveId = command.actionId,
                        originAtStep = command.atStep,
                        contract = headContract,
                        nearTargetTime = 0.0,
                    )
                }
                unit.adoptRoute(
                    listOf(destination),
                    logicalRouteTarget(unit, destination),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
            return
        }

        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = command.actionId,
            atStep = command.atStep,
            target = destination,
            reason = PathSearchReason.ATTACK_PURSUIT,
            executionStep = executionStep,
            targetRange = targetRange,
            isRepair = false,
        )
        when (res) {
            TacticalRouteResolution.Pending -> Unit
            is TacticalRouteResolution.Unreachable -> {
                unit.lastAttackPathAttemptStep = executionStep
                unit.cancelRoute()
                if (unit.tasks.size > 1 && unit.tasks.firstOrNull()?.kind == UnitTaskKind.ATTACK) {
                    unit.attackCommand = null
                    unit.taskQueue = unit.taskQueue.pop()
                }
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            }
            is TacticalRouteResolution.Ready -> {
                unit.lastAttackPathAttemptStep = executionStep
                val endPos = res.points.last()
                val headContract = unit.tasks.firstOrNull()?.motionContract ?: if (targetRange > 0.0) {
                    MotionContract.rangeApproach(destination, targetRange, tracksRouteStall = false, enableLocalAvoidance = true)
                } else {
                    MotionContract.pursuitPoint(endPos)
                }
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = endPos,
                        originMoveId = command.actionId,
                        originAtStep = command.atStep,
                        contract = headContract,
                        nearTargetTime = 0.0,
                    )
                }
                unit.adoptRoute(
                    res.points,
                    logicalRouteTarget(unit, endPos),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
            }
        }
    }

    /**
     * Bounded per-step tactical task dispatcher (`ENG-P018-005`):
     * - Automatically skips dead/completed/invalid intermediate tasks (`ATTACK`, `UNLOAD`, `GUARD` with dead ward)
     *   in O(1) with strict queue-shrink termination (`<= 30` pops);
     * - Executes `PATROL`, `ATTACK`, `ATTACK_MOVE`, `GUARD`, and `UNLOAD` active head tasks cleanly.
     */
    fun advanceTacticalTasks(
        unit: MutableUnit,
        currentScenario: Scenario,
        step: Step,
        @Suppress("UNUSED_PARAMETER") candidate: CandidateStep,
        previousRequest: Boolean,
        loopTimers: LongArray?,
    ) {
        val map = currentScenario.map
        for (iteration in 0 until 32) {
            val head = unit.headTask
            if (head == null) {
                if (unit.attackCommand != null) {
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updateAttackRoute(unit, map, step.stepIndex)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                } else {
                    unit.tacticalCombatTargetId = null
                }
                return
            }
            if (head.kind != UnitTaskKind.ATTACK && unit.attackCommand != null) {
                unit.attackCommand = null
            }
            if (head.kind != UnitTaskKind.ATTACK_MOVE && head.kind != UnitTaskKind.GUARD && unit.tacticalCombatTargetId != null) {
                unit.tacticalCombatTargetId = null
            }
            when (head.kind) {
                UnitTaskKind.BUILD, UnitTaskKind.CONSTRUCT, UnitTaskKind.RECLAIM -> {
                    // If a queued construction task popped into head after an earlier tactical task finished in the same tick,
                    // updateConstruction will service it on the next step (or already serviced it earlier in this step).
                    return
                }
                UnitTaskKind.LOAD_INTO, UnitTaskKind.LOAD_UP -> return
                UnitTaskKind.MOVE -> return
                UnitTaskKind.PATROL -> {
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updatePatrolRoute(unit, map, step.stepIndex, previousRequest)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    return
                }
                UnitTaskKind.ATTACK -> {
                    if (head.queuedPendingStart) {
                        val targetId = head.targetUnitId
                        val vision = context.matchRules.visionFor(unit.ownerPlayerId)
                        val target = targetId?.let { context.units[it] }?.takeIf {
                            canUnitEngageTarget(unit, it, currentScenario, vision)
                        }
                        if (target == null) {
                            unit.attackCommand = null
                            unit.taskQueue = unit.taskQueue.pop()
                            continue
                        }
                        unit.taskQueue = unit.taskQueue.replaceHead(head.copy(queuedPendingStart = false))
                        unit.attackCommand = ManualAttackCommand(target.unitId, head.actionId, head.atStep)
                        unit.lastAttackPathAttemptStep = null
                        context.pendingEvents += Event("attack-started", unit.unitId)
                    }
                    if (unit.attackCommand == null) return
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updateAttackRoute(unit, map, step.stepIndex)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
                UnitTaskKind.ATTACK_MOVE -> {
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updateAttackMoveRoute(unit, currentScenario, step)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
                UnitTaskKind.GUARD -> {
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    updateGuardRoute(unit, currentScenario, step)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
                UnitTaskKind.UNLOAD -> {
                    val beforeSize = unit.taskQueue.size
                    val planT0 = if (loopTimers != null) System.nanoTime() else 0L
                    advanceUnloadTask(unit, currentScenario, step.stepIndex)
                    if (loopTimers != null) loopTimers[0] += (System.nanoTime() - planT0).coerceAtLeast(0L)
                    if (unit.taskQueue.size < beforeSize) continue
                    return
                }
            }
        }
    }

    private fun maxDirectWeaponRange(unit: MutableUnit): Double {
        val ownRange = if (unit.definition.combat != null) UnitCombat.range(unit) else 0.0
        if (unit.attachmentIds.isEmpty()) return ownRange
        var best = ownRange
        for (cid in unit.attachmentIds.values) {
            val child = context.units[cid] ?: continue
            if (child.alive && child.definition.combat != null && BuildingWork.isReady(child)) {
                val r = UnitCombat.range(child)
                if (r > best) best = r
            }
        }
        return best
    }

    private fun canUnitEngageTarget(
        attacker: MutableUnit,
        candidate: MutableUnit,
        input: Scenario,
        vision: com.rustedwarfare.reforge.core.knowledge.VisionSnapshot?,
    ): Boolean {
        if (attacker.definition.combat != null &&
            CombatTargetQuery.canEngageTarget(attacker, candidate, input.players, input.map, vision)
        ) return true
        if (attacker.attachmentIds.isNotEmpty()) {
            for (cid in attacker.attachmentIds.values) {
                val child = context.units[cid] ?: continue
                if (child.alive && child.definition.combat != null && BuildingWork.isReady(child) &&
                    CombatTargetQuery.canEngageTarget(child, candidate, input.players, input.map, vision)
                ) return true
            }
        }
        return false
    }

    private fun sightRadiusPx(unit: MutableUnit, map: MapDefinition): Double =
        (unit.definition.fogOfWarSightRange.coerceAtLeast(0) * map.tileWidth).toDouble()

    fun guardAlertRadius(unit: MutableUnit, map: MapDefinition): Double =
        maxOf(maxDirectWeaponRange(unit) + 120.0, sightRadiusPx(unit, map))

    fun guardLeashRadius(unit: MutableUnit, map: MapDefinition): Double =
        guardAlertRadius(unit, map) + 160.0

    private fun steerTacticalApproach(
        unit: MutableUnit,
        originMoveId: String,
        atStep: Long?,
        destination: Position,
        targetRange: Double,
        map: MapDefinition,
        executionStep: Long,
        reason: PathSearchReason,
        cohortEscort: Boolean = false,
    ): Boolean {
        if (unit.definition.movement.type == MovementType.NONE || UnitLocomotion.movement(unit).moveSpeed <= 0.0) return true
        unit.requestMovement(destination)
        val routeEnd = unit.moveTarget
        val reusable = if (routeEnd != null && unit.pathPoints.isNotEmpty()) {
            if (unit.birthRemaining > 0f) {
                routeEnd == destination
            } else if (targetRange > 0.0) {
                ScreenPlane.distanceSquared(routeEnd, destination) <= (targetRange + 12.0) * (targetRange + 12.0) &&
                    !PlanningCenterTerrain.intersects(context.planningTerrainFor(unit, map), routeEnd, context.routeRadius(unit))
            } else {
                trySpliceMovingTargetTail(
                    unit = unit,
                    map = map,
                    destination = destination,
                    executionStep = executionStep,
                    allowDetourHysteresis = true,
                    attackRange = targetRange,
                )
            }
        } else false
        if (reusable) return true
        if (unit.lastAttackPathAttemptStep == executionStep && !context.currentStepState.movePlanning.hasPendingTactical(unit.unitId)) {
            return true
        }
        val mode = if (cohortEscort) TraversalMode.COHORT_ESCORT else TraversalMode.INDEPENDENT
        if (unit.birthRemaining > 0f) {
            unit.lastAttackPathAttemptStep = executionStep
            val baseContract = if (targetRange > 0.0) {
                MotionContract.rangeApproach(destination, targetRange, tracksRouteStall = false, enableLocalAvoidance = true)
            } else {
                MotionContract.pursuitPoint(destination)
            }
            val contract = if (mode == TraversalMode.INDEPENDENT) baseContract else baseContract.copy(traversalMode = mode)
            val hadLanding = unit.landingMember != null
            unit.updateNavigation {
                it.bindCommandTarget(
                    target = destination,
                    originMoveId = originMoveId,
                    originAtStep = atStep,
                    contract = contract,
                    followsManeuverRoute = false,
                    nearestMoveTarget = null,
                    nearestMoveIsGroup = false,
                    nearTargetTime = 0.0,
                    landingMember = null,
                )
            }
            if (hadLanding) context.currentStepState.landingOccupancy.update(unit)
            unit.adoptRoute(listOf(destination), logicalRouteTarget(unit, destination), context.plannedKnowledgeRevision(unit), context.plannedBuildingRevision(unit))
            return true
        }
        val res = context.resolveBudgetedTacticalRoute(
            unit = unit,
            map = map,
            actionId = originMoveId,
            atStep = atStep,
            target = destination,
            reason = reason,
            executionStep = executionStep,
            targetRange = targetRange,
            isRepair = false,
        )
        return when (res) {
            TacticalRouteResolution.Pending -> true
            is TacticalRouteResolution.Unreachable -> {
                unit.lastAttackPathAttemptStep = executionStep
                unit.cancelRoute()
                false
            }
            is TacticalRouteResolution.Ready -> {
                unit.lastAttackPathAttemptStep = executionStep
                val endPos = res.points.last()
                val baseContract = if (targetRange > 0.0) {
                    MotionContract.rangeApproach(destination, targetRange, tracksRouteStall = false, enableLocalAvoidance = true)
                } else {
                    MotionContract.pursuitPoint(endPos)
                }
                val contract = if (mode == TraversalMode.INDEPENDENT) baseContract else baseContract.copy(traversalMode = mode)
                val hadLanding = unit.landingMember != null
                unit.updateNavigation {
                    it.bindCommandTarget(
                        target = endPos,
                        originMoveId = originMoveId,
                        originAtStep = atStep,
                        contract = contract,
                        followsManeuverRoute = false,
                        nearestMoveTarget = null,
                        nearestMoveIsGroup = false,
                        nearTargetTime = 0.0,
                        landingMember = null,
                    )
                }
                if (hadLanding) context.currentStepState.landingOccupancy.update(unit)
                unit.adoptRoute(
                    res.points,
                    logicalRouteTarget(unit, endPos),
                    context.plannedKnowledgeRevision(unit),
                    context.plannedBuildingRevision(unit),
                )
                true
            }
        }
    }

    private fun updateAttackMoveRoute(unit: MutableUnit, input: Scenario, step: Step) {
        var task = unit.headTask ?: return
        val stepState = context.currentStepState
        val startedFromQueue = task.queuedPendingStart
        if (startedFromQueue) {
            task = task.copy(queuedPendingStart = false)
            unit.taskQueue = unit.taskQueue.replaceHead(task)
        }
        val goal = checkNotNull(task.target)
        val map = input.map
        val weaponRange = maxDirectWeaponRange(unit)

        if (weaponRange > 0.0) {
            val vision = context.matchRules.visionFor(unit.ownerPlayerId)
            val scanRadius = maxOf(weaponRange + 120.0, sightRadiusPx(unit, map))
            val retained = unit.tacticalCombatTargetId?.let { context.units[it] }?.takeIf {
                canUnitEngageTarget(unit, it, input, vision) &&
                    ScreenPlane.distanceSquared(unit.position, it.position) <= (scanRadius + 32.0) * (scanRadius + 32.0)
            }
            val enemy = retained ?: context.spatialIndex.queryAllLayersCenterBox(unit.position, scanRadius)
                .asSequence()
                .filter {
                    canUnitEngageTarget(unit, it, input, vision) &&
                        ScreenPlane.distanceSquared(unit.position, it.position) <= scanRadius * scanRadius
                }
                .minWithOrNull(
                    compareBy<MutableUnit> { ScreenPlane.distanceSquared(unit.position, it.position) }
                        .thenBy { it.unitId },
                )
            if (enemy != null) {
                unit.tacticalCombatTargetId = enemy.unitId
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
                val compositeRange = unit.definition.mech?.kind == MechKind.FOUR_LEGGED
                val stopRange = maxOf(12.0, weaponRange - 4.0)
                if (!bomber && ScreenPlane.distanceSquared(unit.position, enemy.position) <= stopRange * stopRange &&
                    (!compositeRange || NamedWeaponRuntime.inRange(unit, enemy, input.players, map))
                ) {
                    val hadLanding = unit.landingMember != null
                    if (unit.moveTarget != null) {
                        unit.cancelRoute()
                    } else if (hadLanding) {
                        unit.updateNavigation { it.withLandingMember(null) }
                    }
                    if (hadLanding) stepState.landingOccupancy.update(unit)
                    if (unit.definition.combat?.rotateWithBody == true) {
                        AcceleratedSteering.turn(unit, enemy.position, step.delta, context.steeringFaultHook)
                    }
                    return
                }
                val dest = if (bomber) FlightMotion.bomberAttackDestination(unit, enemy.position, map) else enemy.position
                val approachRange = if (bomber || enemy.definition.building == null) 0.0 else maxOf(0.0, weaponRange - 8.0)
                steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:engage",
                    atStep = task.atStep,
                    destination = dest,
                    targetRange = approachRange,
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.ATTACK_PURSUIT,
                    cohortEscort = task.cohortEscort,
                )
                return
            }
        }

        val wasEngaging = unit.tacticalCombatTargetId != null
        if (wasEngaging) {
            unit.tacticalCombatTargetId = null
            unit.lastAttackPathAttemptStep = null
            unit.cancelRoute()
        }
        if (unit.moveTarget == null && !stepState.movePlanning.pending(unit.unitId) && unit.unitId !in stepState.pendingFlowStart) {
            if (ScreenPlane.distanceSquared(unit.position, goal) <= 256.0) {
                stepState.queuedTaskGroups.remove(task.actionId)
                unit.taskQueue = unit.taskQueue.pop()
                return
            }
            if (wasEngaging || startedFromQueue) {
                val savedGroup = stepState.queuedTaskGroups[task.actionId]
                val resumeTask = if (savedGroup != null && task.target != savedGroup.click) {
                    task.copy(target = savedGroup.click).also { unit.taskQueue = unit.taskQueue.replaceHead(it) }
                } else {
                    task
                }
                activatePointMarchTask(
                    unit,
                    resumeTask,
                    input,
                    stepState,
                    groupOverride = savedGroup,
                    emitOptimisticSteer = startedFromQueue,
                )
            } else {
                stepState.queuedTaskGroups.remove(task.actionId)
                unit.taskQueue = unit.taskQueue.pop()
            }
        }
    }

    private fun hasGuardRepairOrBuild(unit: MutableUnit): Boolean =
        BuildingWork.isReady(unit) &&
            unit.definition.maintenance != MaintenanceProfile.SCOUT_BOT &&
            (unit.definition.builder != null || unit.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY)

    private fun guardWorkRange(unit: MutableUnit): Double {
        if (unit.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY) return 230.0
        unit.definition.builder?.let { return it.range.toDouble() }
        return 0.0
    }

    private fun canGuardAssistUnit(worker: MutableUnit, target: MutableUnit, input: Scenario): Boolean {
        if (target === worker || !target.alive || target.reclaimed || target.carriedBy != null || target.attachment != null) return false
        if (target.health == null || target.definition.maximumHealth == null) return false
        if (!isFriendly(worker.ownerPlayerId, target.ownerPlayerId, input.players)) return false
        val unfinished = !BuildingWork.isReady(target)
        val damaged = target.health!! < target.definition.maximumHealth!!
        if (!unfinished && !damaged) return false
        val builder = worker.definition.builder
        val authored = worker.definition.authoredMaintenance
        if (unfinished) {
            if (builder == null) return false
            return target.typeId in builder.buildingTypeIds || target.definition.building != null
        }
        if (authored != null) {
            return authored.canRepair(target.definition)
        }
        return builder != null
    }

    private fun findGuardAssistTarget(
        worker: MutableUnit,
        anchorPos: Position,
        preferredWard: MutableUnit?,
        searchRadius: Double,
        input: Scenario,
    ): MutableUnit? {
        if (preferredWard != null && canGuardAssistUnit(worker, preferredWard, input)) {
            return preferredWard
        }
        return context.spatialIndex.queryAllLayersCenterBox(anchorPos, searchRadius)
            .asSequence()
            .filter {
                canGuardAssistUnit(worker, it, input) &&
                    ScreenPlane.distanceSquared(anchorPos, it.position) <= searchRadius * searchRadius
            }
            .minWithOrNull(
                compareBy<MutableUnit> { if (!BuildingWork.isReady(it)) 0 else 1 }
                    .thenBy { ScreenPlane.distanceSquared(worker.position, it.position) }
                    .thenBy { it.unitId },
            )
    }

    private fun performGuardAssistTick(worker: MutableUnit, target: MutableUnit, input: Scenario, delta: Double) {
        val profile = worker.definition.builder
        val headingDiff = if (profile != null) {
            val independentTurn = profile.independentNanoTurnSpeed
            if (independentTurn != null) {
                val cur = worker.nanoHeading ?: worker.heading
                val desired = ScreenPlane.desired(worker.position, target.position)
                val lim = independentTurn * delta
                val diff = ScreenPlane.difference(desired, cur)
                val next = ScreenPlane.normalize(cur + diff.coerceIn(-lim, lim))
                worker.nanoHeading = next
                ScreenPlane.difference(desired, next)
            } else {
                val turretName = profile.mainNanoTurret
                if (turretName != null && worker.namedWeapons != null && worker.definition.combat?.namedWeapons != null) {
                    val def = checkNotNull(worker.definition.combat?.namedWeapons).byName.getValue(turretName)
                    val st = checkNotNull(worker.namedWeapons).getValue(turretName)
                    st.idleHold = 70f
                    val origin = NamedWeaponRuntime.pivot(worker, def, st)
                    OrdinaryWeapon.turnTo(worker, ScreenPlane.desired(origin, target.position), delta, st, NamedWeaponRuntime.profile(worker, def))
                } else {
                    AcceleratedSteering.turn(worker, target.position, delta, context.steeringFaultHook)
                }
            }
        } else 0.0
        if (kotlin.math.abs(headingDiff) >= 30.0) return

        worker.constructionWorking = true
        if (!BuildingWork.isReady(target)) {
            val site = target.definition.siteConstruction ?: return
            val techMult = when (target.definition.techLevel) {
                2 -> 0.5f
                3 -> 0.25f
                else -> 1f
            }
            val speedMult = profile?.buildSpeedMultiplier ?: 1f
            target.constructionProgress = minOf(1f, target.constructionProgress + site.rate * techMult * speedMult * delta.toFloat())
            if (BuildingWork.isReady(target)) {
                if (target.definition.building != null) {
                    context.matchRules.recordBuildingConstructedFromAssist(target.ownerPlayerId)
                }
                context.pendingEvents += Event("construction-completed", target.unitId)
            }
            return
        }
        val curHp = target.health ?: return
        val maxHp = target.definition.maximumHealth ?: return
        if (curHp >= maxHp) return
        val rate = if (worker.definition.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY) {
            0.2f
        } else {
            profile?.repairRate ?: 0.5f
        }
        val authored = worker.definition.authoredMaintenance != null
        val nextHp = if (authored) curHp + rate.toDouble() * delta else (curHp.toFloat() + rate * delta.toFloat()).toDouble()
        val capHp = if (authored) maxHp else maxHp.toFloat().toDouble()
        target.health = minOf(capHp, nextHp)
    }

    private fun updateGuardRoute(unit: MutableUnit, input: Scenario, step: Step) {
        var task = unit.headTask ?: return
        val map = input.map
        val stepState = context.currentStepState
        val alertRadius = guardAlertRadius(unit, map)
        val leashRadius = alertRadius + 160.0
        val weaponRange = maxDirectWeaponRange(unit)
        val vision = context.matchRules.visionFor(unit.ownerPlayerId)

        if (task.targetUnitId != null) {
            val rawWard = context.units[task.targetUnitId]
            val effectiveWard = rawWard?.let { rw -> rw.carriedBy?.let { context.units[it]?.takeIf { c -> c.alive } } ?: rw }
            if (rawWard == null || !rawWard.alive || rawWard.reclaimed ||
                effectiveWard == null ||
                !isFriendly(unit.ownerPlayerId, rawWard.ownerPlayerId, input.players) ||
                !context.matchRules.isVisibleTo(unit.ownerPlayerId, effectiveWard.position, effectiveWard.nativeTransportPlacement)
            ) {
                unit.tacticalCombatTargetId = null
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                unit.cancelRoute()
                unit.taskQueue = unit.taskQueue.pop()
                return
            }
            val wardPos = Transport.queryPosition(effectiveWard, map)
            val escortRadius = maxOf(52.0, unit.definition.radius + effectiveWard.definition.radius + 26.0)
            val distToWard = kotlin.math.hypot(unit.position.x - wardPos.x, unit.position.y - wardPos.y)

            var returning = task.guardReturningToAnchor
            if (!returning && distToWard > alertRadius) {
                returning = true
                unit.tacticalCombatTargetId = null
                task = task.copy(guardReturningToAnchor = true)
                unit.taskQueue = unit.taskQueue.replaceHead(task)
            } else if (returning && distToWard <= escortRadius + 24.0) {
                returning = false
                task = task.copy(guardReturningToAnchor = false)
                unit.taskQueue = unit.taskQueue.replaceHead(task)
            }

            if (returning) {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:pullback",
                    atStep = task.atStep,
                    destination = wardPos,
                    targetRange = escortRadius,
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.USER_MOVE,
                    cohortEscort = task.cohortEscort,
                )
                return
            }

            if (weaponRange > 0.0) {
                val retained = unit.tacticalCombatTargetId?.let { context.units[it] }?.takeIf {
                    canUnitEngageTarget(unit, it, input, vision) &&
                        distToWard <= alertRadius
                }
                val enemy = retained ?: context.spatialIndex.queryAllLayersCenterBox(wardPos, alertRadius)
                    .asSequence()
                    .filter {
                        canUnitEngageTarget(unit, it, input, vision) &&
                            ScreenPlane.distanceSquared(wardPos, it.position) <= alertRadius * alertRadius
                    }
                    .minWithOrNull(
                        compareBy<MutableUnit> { ScreenPlane.distanceSquared(wardPos, it.position) }
                            .thenBy { it.unitId },
                    )
                if (enemy != null) {
                    unit.tacticalCombatTargetId = enemy.unitId
                    stepState.movePlanning.cancel(unit.unitId)
                    stepState.pendingFlowStart.remove(unit.unitId)
                    val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
                    val stopRange = maxOf(12.0, weaponRange - 4.0)
                    if (!bomber && ScreenPlane.distanceSquared(unit.position, enemy.position) <= stopRange * stopRange) {
                        if (unit.moveTarget != null) unit.cancelRoute()
                        if (unit.definition.combat?.rotateWithBody == true) {
                            AcceleratedSteering.turn(unit, enemy.position, step.delta, context.steeringFaultHook)
                        }
                        return
                    }
                    val dest = if (bomber) FlightMotion.bomberAttackDestination(unit, enemy.position, map) else enemy.position
                    steerTacticalApproach(
                        unit = unit,
                        originMoveId = "${task.actionId}:intercept",
                        atStep = task.atStep,
                        destination = dest,
                        targetRange = if (bomber || enemy.definition.building == null) 0.0 else maxOf(0.0, weaponRange - 8.0),
                        map = map,
                        executionStep = step.stepIndex,
                        reason = PathSearchReason.ATTACK_PURSUIT,
                        cohortEscort = task.cohortEscort,
                    )
                    return
                } else if (unit.tacticalCombatTargetId != null) {
                    unit.tacticalCombatTargetId = null
                    unit.cancelRoute()
                }
            }

            if (hasGuardRepairOrBuild(unit)) {
                val workRange = guardWorkRange(unit)
                val assistScan = minOf(alertRadius, maxOf(workRange + 48.0, escortRadius + workRange))
                val assist = findGuardAssistTarget(unit, wardPos, effectiveWard, assistScan, input)
                if (assist != null) {
                    val seaBonus = if (assist.definition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                    val effRange = workRange + seaBonus
                    if (ScreenPlane.distanceSquared(unit.position, assist.position) <= effRange * effRange) {
                        stepState.movePlanning.cancel(unit.unitId)
                        stepState.pendingFlowStart.remove(unit.unitId)
                        if (unit.moveTarget != null) unit.cancelRoute()
                        performGuardAssistTick(unit, assist, input, step.delta)
                        return
                    } else if (ScreenPlane.distanceSquared(wardPos, assist.position) <= alertRadius * alertRadius) {
                        steerTacticalApproach(
                            unit = unit,
                            originMoveId = "${task.actionId}:assist",
                            atStep = task.atStep,
                            destination = assist.position,
                            targetRange = maxOf(24.0, effRange * 0.85),
                            map = map,
                            executionStep = step.stepIndex,
                            reason = PathSearchReason.CONSTRUCTION_APPROACH,
                            cohortEscort = task.cohortEscort,
                        )
                        return
                    }
                }
            }

            if (distToWard > escortRadius + 16.0) {
                steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:escort",
                    atStep = task.atStep,
                    destination = wardPos,
                    targetRange = escortRadius,
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.USER_MOVE,
                    cohortEscort = task.cohortEscort,
                )
            } else {
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                if (unit.moveTarget != null) unit.cancelRoute()
            }
            return
        }

        // Ground point guard (`task.target != null`)
        val anchor = checkNotNull(task.target)
        val distToAnchor = kotlin.math.hypot(unit.position.x - anchor.x, unit.position.y - anchor.y)
        val settleRadius = 28.0
        val hysteresisResetRadius = maxOf(48.0, minOf(100.0, alertRadius * 0.4))

        var returning = task.guardReturningToAnchor
        if (!returning && distToAnchor > leashRadius) {
            returning = true
            unit.tacticalCombatTargetId = null
            task = task.copy(guardReturningToAnchor = true)
            unit.taskQueue = unit.taskQueue.replaceHead(task)
        } else if (returning && distToAnchor <= hysteresisResetRadius) {
            returning = false
            task = task.copy(guardReturningToAnchor = false)
            unit.taskQueue = unit.taskQueue.replaceHead(task)
        }

        if (returning) {
            stepState.movePlanning.cancel(unit.unitId)
            stepState.pendingFlowStart.remove(unit.unitId)
            steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:leash",
                atStep = task.atStep,
                destination = anchor,
                targetRange = settleRadius * 0.5,
                map = map,
                executionStep = step.stepIndex,
                reason = PathSearchReason.USER_MOVE,
                cohortEscort = task.cohortEscort,
            )
            return
        }

        if (weaponRange > 0.0) {
            val retained = unit.tacticalCombatTargetId?.let { context.units[it] }?.takeIf {
                canUnitEngageTarget(unit, it, input, vision) &&
                    distToAnchor <= leashRadius
            }
            val enemy = retained ?: context.spatialIndex.queryAllLayersCenterBox(anchor, alertRadius)
                .asSequence()
                .filter {
                    canUnitEngageTarget(unit, it, input, vision) &&
                        ScreenPlane.distanceSquared(anchor, it.position) <= alertRadius * alertRadius
                }
                .minWithOrNull(
                    compareBy<MutableUnit> { ScreenPlane.distanceSquared(unit.position, it.position) }
                        .thenBy { it.unitId },
                )
            if (enemy != null) {
                unit.tacticalCombatTargetId = enemy.unitId
                stepState.movePlanning.cancel(unit.unitId)
                stepState.pendingFlowStart.remove(unit.unitId)
                val bomber = unit.definition.attackMovement == AttackMovementProfile.BOMBER
                val stopRange = maxOf(12.0, weaponRange - 4.0)
                if (!bomber && ScreenPlane.distanceSquared(unit.position, enemy.position) <= stopRange * stopRange) {
                    if (unit.moveTarget != null) unit.cancelRoute()
                    if (unit.definition.combat?.rotateWithBody == true) {
                        AcceleratedSteering.turn(unit, enemy.position, step.delta, context.steeringFaultHook)
                    }
                    return
                }
                val dest = if (bomber) FlightMotion.bomberAttackDestination(unit, enemy.position, map) else enemy.position
                steerTacticalApproach(
                    unit = unit,
                    originMoveId = "${task.actionId}:intercept",
                    atStep = task.atStep,
                    destination = dest,
                    targetRange = if (bomber || enemy.definition.building == null) 0.0 else maxOf(0.0, weaponRange - 8.0),
                    map = map,
                    executionStep = step.stepIndex,
                    reason = PathSearchReason.ATTACK_PURSUIT,
                    cohortEscort = task.cohortEscort,
                )
                return
            } else if (unit.tacticalCombatTargetId != null) {
                unit.tacticalCombatTargetId = null
                unit.cancelRoute()
            }
        }

        if (distToAnchor > settleRadius + 8.0) {
            steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:anchor",
                atStep = task.atStep,
                destination = anchor,
                targetRange = settleRadius * 0.5,
                map = map,
                executionStep = step.stepIndex,
                reason = PathSearchReason.USER_MOVE,
                cohortEscort = task.cohortEscort,
            )
            return
        }

        stepState.movePlanning.cancel(unit.unitId)
        stepState.pendingFlowStart.remove(unit.unitId)
        if (unit.moveTarget != null) unit.cancelRoute()
        if (hasGuardRepairOrBuild(unit)) {
            val workRange = guardWorkRange(unit)
            val assist = findGuardAssistTarget(unit, unit.position, null, workRange + 110.0, input)
            if (assist != null) {
                val seaBonus = if (assist.definition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA) 110.0 else 0.0
                val effRange = workRange + seaBonus
                if (ScreenPlane.distanceSquared(unit.position, assist.position) <= effRange * effRange) {
                    performGuardAssistTick(unit, assist, input, step.delta)
                }
            }
        }
    }

    private fun advanceUnloadTask(unit: MutableUnit, input: Scenario, executionStep: Long) {
        val task = unit.headTask ?: return
        val trState = unit.transportState
        if (trState == null || trState.passengerIds.isEmpty()) {
            context.currentStepState.movePlanning.cancel(unit.unitId)
            unit.cancelRoute()
            unit.taskQueue = unit.taskQueue.pop()
            return
        }
        val target = task.target
        if (target != null && !trState.unloading && ScreenPlane.distanceSquared(unit.position, target) > 24.0 * 24.0) {
            val reachable = steerTacticalApproach(
                unit = unit,
                originMoveId = "${task.actionId}:unload-approach",
                atStep = task.atStep,
                destination = target,
                targetRange = 16.0,
                map = input.map,
                executionStep = executionStep,
                reason = PathSearchReason.USER_MOVE,
            )
            if (!reachable) {
                unit.taskQueue = unit.taskQueue.pop()
                context.pendingEvents += Event("path-unreachable", unit.unitId)
            }
            return
        }
        context.currentStepState.movePlanning.cancel(unit.unitId)
        if (unit.moveTarget != null) unit.cancelRoute()
        if (!trState.unloading) {
            val err = Transport.requestUnload(unit, true, input.map)
            if (err != null) {
                unit.taskQueue = unit.taskQueue.pop()
                context.pendingEvents += Event("unload-blocked", unit.unitId)
            } else {
                context.pendingEvents += Event("unload-started", unit.unitId)
            }
        }
    }

    // ---- Sandbox setup commands ----

    fun validateSandboxSpawn(command: SandboxCommand.Spawn, generation: Long, sequence: Long): SimulationError? {
        val id = UnitRegistration.sandboxId(command.ownerPlayerId, generation, sequence)
        return validateSandboxSpawn(command, id, context.currentStepState)
    }

    private fun validateSandboxSpawn(command: SandboxCommand.Spawn, id: String, state: StepState): SimulationError? {
        val input = checkNotNull(context.currentScenario)
        fun rejected(code: String) = SimulationError(code, "Sandbox spawn rejected: $code")
        val definition = input.unitDefinitions[command.typeId] ?: return rejected("unknown-type")
        if (definition.attachmentLayout != null || definition.attachmentModule != null)
            return rejected("opening-only-type")
        if (id in state.units)
            return rejected("duplicate-unit-id")
        if (input.players.none { it.playerId == command.ownerPlayerId }) return rejected("unknown-owner")
        if (command.state == SandboxInitialState.DAMAGED && definition.maximumHealth == null)
            return rejected("unsupported-state")
        if (definition.production != null && state.productionLedger == null) return rejected("unsupported-type")
        if (!command.heading.isFinite() || !MapBounds.containsHull(
                input.map,
                command.position,
                command.heading,
                definition.movementCollision,
            )
        ) return rejected("invalid-placement")
        if (definition.building?.requiresResourcePool != true && definition.movement.type != MovementType.AIR &&
            CenterTerrain.intersects(
                state.buildingTerrain?.collisionMap ?: input.map,
                command.position,
                definition.foundationMovementType,
            )
        ) return rejected("invalid-placement")
        if (definition.building != null) {
            val cells = try {
                BuildingTerrain.placementCells(input.map, definition, command.position, state.buildingTerrain?.cells.orEmpty())
            } catch (_: BuildingInitializationException) {
                return rejected("invalid-placement")
            }
            val minX = cells.minOf { it.first } * input.map.tileWidth.toDouble()
            val maxX = (cells.maxOf { it.first } + 1) * input.map.tileWidth.toDouble()
            val minY = cells.minOf { it.second } * input.map.tileHeight.toDouble()
            val maxY = (cells.maxOf { it.second } + 1) * input.map.tileHeight.toDouble()
            if (state.spatialIndex.queryAllLayersBounds(minX, maxX, minY, maxY).any { unit ->
                    unit.alive && unit.definition.building == null && UnitLocomotion.movement(unit).type != MovementType.AIR &&
                        (MapBounds.cell(unit.position.x, input.map.tileWidth, input.map.widthTiles) to
                            MapBounds.cell(unit.position.y, input.map.tileHeight, input.map.heightTiles)) in cells
                }
            ) return rejected("invalid-placement")
        }
        return null
    }

    fun advanceSandbox(
        step: Step,
        commands: List<Pair<SandboxCommandRequest, SandboxCommand>>,
        materializeObservation: Boolean = true,
    ): Pair<Observation, List<SandboxCommandReceipt>> {
        val results = mutableListOf<SandboxCommandReceipt>()
        val observation = context.advanceInternal(step, materializeObservation = materializeObservation) {
            for ((request, command) in commands) {
                when (command) {
                    SandboxCommand.Help -> error("Help cannot be queued")
                    is SandboxCommand.Credits -> results += applySandboxCredits(request, command, step.stepIndex)
                    is SandboxCommand.Destroy -> results += applySandboxUnitChange(request, command, command.unitId, null, step.stepIndex)
                    is SandboxCommand.Health -> results += applySandboxUnitChange(request, command, command.unitId, command.amount, step.stepIndex)
                    is SandboxCommand.SpawnBatch -> results += applySandboxBatch(request, command, step.stepIndex)
                    is SandboxCommand.ProjectileBatch -> results += applySandboxProjectiles(request, command, step.stepIndex)
                    is SandboxCommand.Spawn -> {
                        val id = UnitRegistration.sandboxId(command.ownerPlayerId, request.generation, request.sequence)
                        val error = validateSandboxSpawn(command, id, context.currentStepState)
                        if (error != null) {
                            results += SandboxCommandReceipt(
                                request.sequence,
                                request.generation,
                                context.world.id,
                                SandboxCommandStatus.REJECTED,
                                command,
                                step.stepIndex,
                                code = error.code,
                            )
                        } else {
                            val born = UnitRegistration.sandbox(context.currentStepState, checkNotNull(context.currentScenario), command, id)
                            context.pendingEvents += Event("unit-spawned", born.unitId)
                            results += SandboxCommandReceipt(
                                request.sequence,
                                request.generation,
                                context.world.id,
                                SandboxCommandStatus.APPLIED,
                                command,
                                step.stepIndex,
                                born.unitId,
                            )
                        }
                    }
                }
            }
        }
        return observation to results
    }

    private fun applySandboxCredits(
        request: SandboxCommandRequest,
        command: SandboxCommand.Credits,
        stepIndex: Long,
    ): SandboxCommandReceipt {
        fun rejected(code: String) = SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.REJECTED,
            command,
            stepIndex,
            code = code,
        )
        val player = command.playerId
        if (checkNotNull(context.currentScenario).players.none { it.playerId == player }) return rejected("unknown-owner")
        val ledger = context.productionLedger ?: return rejected("economy-unavailable")
        return when (val adjusted = ledger.adjustSandboxCredits(player, command.amount) { sandboxRefunds(player) }) {
            is SandboxCreditAdjustment.Rejected -> rejected(adjusted.code)
            is SandboxCreditAdjustment.Accepted -> {
                context.productionLedger = adjusted.ledger
                SandboxCommandReceipt(
                    request.sequence,
                    request.generation,
                    context.world.id,
                    SandboxCommandStatus.APPLIED,
                    command,
                    stepIndex,
                    credits = adjusted.change,
                )
            }
        }
    }

    private fun sandboxRefunds(player: String): Sequence<Long> = sequence {
        for (unit in context.units.values) {
            if (!unit.alive || unit.ownerPlayerId != player) continue
            context.currentScenario?.let { input ->
                val siteRefund = context.buildingWork.siteCancellationRefund(unit, input)
                if (siteRefund > 0L) yield(siteRefund)
            }
            context.ordinaryUpgrades?.pendingRefunds(unit.unitId)?.let { yieldAll(it) }
            for (item in unit.customActionState.queue) yield(item.cost)
            for (item in unit.ordnance.queue) yield(item.action.cost)
            yield(unit.attachmentInterceptor.rounds.size * ANTI_NUKE_AMMO_COST)
            when (val order = unit.attachmentOrder) {
                is AttachmentOrder.Paid -> yield(order.cost)
                is AttachmentOrder.Cancel -> {
                    yield(order.action.refund)
                    yield(order.displacedUpgrade?.cost ?: 0L)
                }
                is AttachmentOrder.Reclaim -> yield(order.action.refund)
                null -> Unit
            }
        }
    }

    private fun applySandboxUnitChange(
        request: SandboxCommandRequest,
        command: SandboxCommand,
        unitId: String,
        amount: Double?,
        stepIndex: Long,
    ): SandboxCommandReceipt {
        fun rejected(code: String) = SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.REJECTED,
            command,
            stepIndex,
            code = code,
        )
        val unit = context.units[unitId] ?: return rejected("unknown-unit")
        if (!unit.alive || unit.deathPending || unit.reclaimed) return rejected("inactive-unit")
        if (unit.definition.attachmentModule?.empty == true) return rejected("unit-unavailable")
        val binding = unit.attachment
        if (binding != null) {
            val parent = context.units[binding.parentId]
            if (parent == null || !parent.alive || parent.deathPending || parent.reclaimed)
                return rejected("inactive-unit")
        }
        val before = unit.health
        val after = if (amount == null) before?.let { 0.0 } else {
            if (before == null) return rejected("health-unavailable")
            (before + amount).coerceIn(0.0, checkNotNull(unit.definition.maximumHealth))
        }
        unit.health = after
        if (after == null) unit.destroyedWithoutHealth = true
        val destroyed = amount == null || after == 0.0
        unit.sandboxPreservesPositiveAttachmentHealth = binding != null && after != null && after > 0.0 && after < 1.0
        if (binding == null && destroyed) context.combat.processDeath(unit)
        return SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.APPLIED,
            command,
            stepIndex,
            unitId,
            unitChange = SandboxUnitChange(unitId, before, after, destroyed),
        )
    }

    private fun applySandboxBatch(
        request: SandboxCommandRequest,
        batch: SandboxCommand.SpawnBatch,
        atStep: Long,
    ): SandboxCommandReceipt {
        val current = context.currentStepState
        // Registration updates only the new unit and replaces the registries and terrain it touches.
        val stagedUnits = LinkedHashMap(current.units)
        val staged = current.copy(units = stagedUnits, spatialIndex = current.spatialIndex.fork(stagedUnits))
        val generated = linkedMapOf<String, String>()
        val input = checkNotNull(context.currentScenario)
        for ((index, entry) in batch.entries.withIndex()) {
            val spawn = entry.spawn
            val id = UnitRegistration.sandboxBatchId(spawn.ownerPlayerId, request.generation, request.sequence, index)
            val reason = validateSandboxSpawn(spawn, id, staged)?.code
                ?: "deployment-identities-exhausted".takeIf {
                    staged.nextObjectId == Long.MAX_VALUE || staged.lastBirthSerial == Long.MAX_VALUE
                }
            if (reason != null) return SandboxCommandReceipt(
                request.sequence,
                request.generation,
                context.world.id,
                SandboxCommandStatus.REJECTED,
                batch,
                atStep,
                code = reason,
                failedEntry = index,
            )
            UnitRegistration.sandbox(staged, input, spawn, id)
            generated[entry.alias] = id
        }
        current.units = staged.units
        current.spatialIndex = staged.spatialIndex
        current.productionLedger = staged.productionLedger
        current.ordinaryUpgrades = staged.ordinaryUpgrades
        current.buildingTerrain = staged.buildingTerrain
        current.nextObjectId = staged.nextObjectId
        current.lastBirthSerial = staged.lastBirthSerial
        for (id in generated.values) context.pendingEvents += Event("unit-spawned", id)
        return SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.APPLIED,
            batch,
            atStep,
            generated = Collections.unmodifiableMap(generated),
        )
    }

    private fun applySandboxProjectiles(
        request: SandboxCommandRequest,
        batch: SandboxCommand.ProjectileBatch,
        atStep: Long,
    ): SandboxCommandReceipt {
        val input = checkNotNull(context.currentScenario)
        val staged = linkedMapOf<String, MutableProjectile>()
        var id = context.nextObjectId
        for ((index, entry) in batch.entries.withIndex()) {
            fun reject(reason: String) = SandboxCommandReceipt(
                request.sequence,
                request.generation,
                context.world.id,
                SandboxCommandStatus.REJECTED,
                batch,
                atStep,
                code = reason,
                failedEntry = index,
            )
            if (id == Long.MAX_VALUE) return reject("deployment-identities-exhausted")
            if (input.combatContract == null) return reject("deployment-combat-unavailable")
            val source = context.units[entry.sourceUnitId]?.takeIf { it.alive && it.carriedBy == null && BuildingWork.isReady(it) }
                ?: return reject("unknown-projectile-source")
            val target = context.units[entry.targetUnitId]?.takeIf { CombatTargetQuery.isEnemy(source, it, input.players) }
                ?: return reject("unknown-projectile-target")
            val shot = if (source.definition.nuclearSilo?.kind == NuclearSiloKind.LAUNCHER) {
                if (entry.weapon != null && entry.weapon != "siloTop") return reject("unknown-projectile-weapon")
                if (!input.nukesEnabled) return reject("nukes-disabled")
                NuclearOrdnance.projectile(source, PendingOrdnance(OrdnanceAction.LAUNCH, target = target.position), id)
            } else {
                // Depth and flight conversions use specialized projectile factories outside this finite setup command.
                if (source.definition.submarine != null || source.amphibiousState != null ||
                    source.definition.transport == TransportProfile.NAUTILUS_SUBMERGED
                ) return reject("unsupported-projectile-source-form")
                val combat = UnitCombat.profile(source) ?: return reject("unknown-projectile-weapon")
                val catalog = combat.weaponAssembly
                val named = if (entry.weapon == null) catalog.slots.singleOrNull() else catalog.byName[entry.weapon]
                if (named == null && (entry.weapon != null || catalog.slots.isNotEmpty()))
                    return reject("unknown-projectile-weapon")
                val definition = named?.definition
                if (!CombatTargetQuery.canAttackAirCategory(source, target, input.map) ||
                    definition?.let {
                        !it.canShoot || !CombatTargetQuery.weaponAllows(target, it) ||
                            !CombatTargetQuery.conditionAllows(source, target, it, input.map)
                    } == true
                ) return reject("projectile-target-ineligible")
                val effective = if (catalog.usesNamedState) named?.profile ?: combat else combat
                val profile = effective.projectile
                if (profile.ground != null || profile.missile != null || profile.beam != null || profile.flame || profile.lightning ||
                    profile.retargetOnDeath
                ) return reject("unsupported-deployment-projectile")
                val heading = ScreenPlane.desired(source.position, target.position)
                val pose = definition?.let { source.namedWeapons?.get(it.name) } ?: source.combat
                    ?: return reject("unknown-projectile-weapon")
                val aimed = pose.copy(turretHeading = heading)
                val muzzle = if (definition == null || !catalog.usesNamedState) OrdinaryWeapon.muzzle(source, aimed, effective)
                else NamedWeaponRuntime.muzzle(source, definition, aimed)
                MutableProjectile(
                    id,
                    source.unitId,
                    target.unitId,
                    muzzle,
                    heading,
                    profile.life,
                    Position(0.0, 0.0),
                    0f,
                    profile.speed,
                    profile.directDamage,
                    source.height,
                    deflectionHealth = profile.deflectionHealth,
                    instant = profile.instant,
                    nonDeflectable = profile.nonDeflectable,
                    sourceWeaponName = definition?.name,
                    acceleration = profile.acceleration,
                    splash = profile.splash,
                    ballistic = profile.ballistic,
                    damageModifiers = profile.damageModifiers,
                    sourceOwnerId = source.ownerPlayerId,
                    steering = profile.steering,
                    endOfLife = profile.endOfLife,
                )
            }
            staged[entry.alias] = shot
            id++
        }
        context.nextObjectId = id
        for (shot in staged.values) {
            context.projectiles += shot
            context.pendingProjectileEvents += ProjectileEventObservation("born", context.combat.projectileObservation(shot))
        }
        return SandboxCommandReceipt(
            request.sequence,
            request.generation,
            context.world.id,
            SandboxCommandStatus.APPLIED,
            batch,
            atStep,
            projectileIds = Collections.unmodifiableMap(staged.mapValues { it.value.objectId }),
        )
    }

    fun sandboxProjectileEvidence(ids: Set<Long>): List<SandboxProjectileEvidence> {
        val observation = context.observe()
        val live = observation.projectiles.filter { it.objectId in ids }.map {
            SandboxProjectileEvidence(it.objectId, "live", it.position)
        }
        val events = observation.projectileEvents.filter { it.projectile.objectId in ids }.map {
            SandboxProjectileEvidence(it.projectile.objectId, it.kind, it.projectile.position, it.interceptorUnitId)
        }
        return events + live
    }
}
