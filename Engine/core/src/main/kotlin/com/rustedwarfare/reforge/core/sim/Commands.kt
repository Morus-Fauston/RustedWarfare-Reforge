package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

sealed interface Action {
    val actionId: String
    val actorPlayerId: String
    val unitId: String
    val world: WorldHandle
    val atStep: Long?
    val worldId: String? get() = null
}

enum class LoadDirection { INTO, UP }

/** A named content action is queued independently of the unit's movement orders. */
data class UnitAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val actionName: String,
    override val world: WorldHandle,
    val cancelQueued: Boolean = false,
    override val atStep: Long? = null,
    val target: Position? = null,
    override val worldId: String? = null,
) : Action

data class UnloadAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val unloading: Boolean,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val target: Position? = null,
    val append: Boolean = false,
    override val worldId: String? = null,
) : Action

/** INTO orders the passenger; UP orders the carrier. Both use ordinary owner permissions. */
data class LoadAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val targetUnitId: String,
    val direction: LoadDirection,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val append: Boolean = false,
) : Action

/** Native Fly/Dive intent; physical altitude and passage category change independently. */
data class AmphibiousFlightAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val flying: Boolean,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

/** Native Surface/Dive intent, independent from actual depth and the current movement order. */
data class SubmarineDepthAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val surface: Boolean,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

data class BuildAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val buildingTypeId: String,
    val target: Position,
    val buildingNonce: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val append: Boolean = false,
    override val worldId: String? = null,
) : Action

data class RepairUnitAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val targetUnitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val append: Boolean = false,
) : Action

data class ReclaimUnitAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val targetUnitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val append: Boolean = false,
) : Action

data class ResumeConstructionAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val targetUnitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val append: Boolean = false,
) : Action

/** Cancels an own under-construction building, refunding its construction price and removing the site. */
data class CancelConstructionAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

data class UpgradeAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val upgradeId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

data class CancelUpgradeAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val upgradeId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

data class ProduceAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val productionTypeId: String,
    val unitNonce: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

data class CancelProductionAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val productionTypeId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

data class AttackAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val targetUnitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val append: Boolean = false,
) : Action

data class MoveAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val target: Position,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val cohortEscort: Boolean = false,
    val append: Boolean = false,
    val cohortBatchId: String? = null,
    val formationTargetHeading: Double? = null,
    val rallyApproachLinkId: String? = null,
    override val worldId: String? = null,
) : Action

/**
 * Advances toward [target] (sharing group flow-fields and cluster landings on multi-select),
 * automatically engaging visible legal hostiles en route and resuming to [target] once clear (`ENG-P018-005`).
 */
data class AttackMoveAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val target: Position,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val cohortEscort: Boolean = false,
    val append: Boolean = false,
    val cohortBatchId: String? = null,
    val formationTargetHeading: Double? = null,
    val rallyApproachLinkId: String? = null,
    override val worldId: String? = null,
) : Action

/**
 * Dual-target guard command (`ENG-P018-005`):
 * - Friendly unit escort when [targetUnitId] is non-null and [target] is null;
 * - Ground anchor defense when [target] is non-null and [targetUnitId] is null.
 */
data class GuardAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val target: Position? = null,
    val targetUnitId: String? = null,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val cohortEscort: Boolean = false,
    val append: Boolean = false,
    val cohortBatchId: String? = null,
    override val worldId: String? = null,
) : Action

data class StopAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

data class PatrolAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val target: Position,
    val append: Boolean,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val cohortEscort: Boolean = false,
    val cohortBatchId: String? = null,
    val formationTargetHeading: Double? = null,
    override val worldId: String? = null,
) : Action

data class SelectAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    override val worldId: String? = null,
) : Action

/** Match-level voluntary surrender action for Standard / Elimination skirmish modes (ENG-P018-004). */
data class SurrenderAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    override val unitId: String = "",
) : Action

/**
 * Places one or more player-scoped construction blueprints into the global blueprint pool (`ENG-P024-004` / `ADR-020`).
 * Never deducts credits at planning time and strictly obeys `ADR-015` unexplored-fog isolation.
 */
data class PlaceBlueprintAction(
    override val actionId: String,
    override val actorPlayerId: String,
    val placements: List<BlueprintPlacementRequest>,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    override val unitId: String = "",
    override val worldId: String? = null,
) : Action

/**
 * Cancels own unbuilt construction blueprints by explicit IDs and/or world-space bounding rectangle (`ENG-P024-004`).
 * Also removes any queued builder tasks referencing the cancelled blueprints.
 */
data class CancelBlueprintAction(
    override val actionId: String,
    override val actorPlayerId: String,
    val blueprintIds: Set<String> = emptySet(),
    val areaMin: Position? = null,
    val areaMax: Position? = null,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    override val unitId: String = "",
    override val worldId: String? = null,
) : Action

/**
 * Forces one or more own eligible builders to prioritize constructing an own blueprint (`ENG-P024-004` / `ADR-020`).
 */
data class ExpediteBlueprintAction(
    override val actionId: String,
    override val actorPlayerId: String,
    val blueprintId: String,
    val builderUnitIds: List<String>,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val append: Boolean = false,
    override val unitId: String = "",
    override val worldId: String? = null,
) : Action

/**
 * Converts eligible own destroyed-building wrecks (by IDs and/or world-space rectangle) into regular
 * construction blueprints (`ENG-P024-004` / `ADR-020`).
 */
data class RebuildDestroyedAction(
    override val actionId: String,
    override val actorPlayerId: String,
    val recordIds: Set<String> = emptySet(),
    val areaMin: Position? = null,
    val areaMax: Position? = null,
    val forceBaseTier: Boolean = false,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    override val unitId: String = "",
    override val worldId: String? = null,
) : Action

/**
 * Removes stale own destroyed-building rebuild records by explicit IDs and/or world-space bounding rectangle.
 * Strictly owner-isolated and completely decoupled from transient battlefield wreck entities.
 */
data class EraseDestroyedRecordAction(
    override val actionId: String,
    override val actorPlayerId: String,
    val recordIds: Set<String> = emptySet(),
    val areaMin: Position? = null,
    val areaMax: Position? = null,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    override val unitId: String = "",
    override val worldId: String? = null,
) : Action

/**
 * Anchors a mobile unit in place: cancels routes/tasks, prevents friendly contact displacement,
 * and allows firing only at visible hostiles within weapon range without chasing (`ENG-P024-004`).
 */
data class HoldPositionAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
) : Action

enum class RallyThresholdTier(val ratio: Double, val defaultTimeoutSteps: Long?) {
    FAST_60(0.60, 300L),
    STANDARD_85(0.85, 450L),
    FULL_100(1.00, null),
}

enum class RallyReleaseReason {
    WAITING,
    THRESHOLD_REACHED,
    RELEASED_BY_TIMEOUT,
    RELEASED_MANUALLY,
}

data class RallyWaitAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    val target: Position,
    val tier: RallyThresholdTier = RallyThresholdTier.STANDARD_85,
    val timeoutSteps: Long? = tier.defaultTimeoutSteps,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    val cohortEscort: Boolean = false,
    val append: Boolean = false,
    val cohortBatchId: String? = null,
    val rallyApproachLinkId: String? = null,
    override val worldId: String? = null,
) : Action

/** A campaign interaction is always evaluated at the scheduled simulation boundary. */
data class ScriptButtonAction(
    override val actionId: String,
    override val actorPlayerId: String,
    val buttonId: String,
    override val world: WorldHandle,
    override val atStep: Long,
    override val worldId: String? = null,
) : Action {
    override val unitId: String get() = ""
}

data class ReleaseRallyAction(
    override val actionId: String,
    override val actorPlayerId: String,
    val missionId: Long,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    override val unitId: String = "",
    override val worldId: String? = null,
) : Action

enum class FormationShape {
    LINE,
    COLUMN,
    RECTANGLE,
}

enum class FormationSpacingTier(val multiplier: Double) {
    TIGHT(1.05),
    STANDARD(1.30),
    LOOSE(1.75),
}

enum class FormationAssignmentStrategy {
    ROLE_LAYERED,
    NEAREST_MIN_CROSS,
}

data class FormationSpec(
    val lineStart: Position,
    val lineEnd: Position,
    val shape: FormationShape = FormationShape.RECTANGLE,
    val spacing: FormationSpacingTier = FormationSpacingTier.STANDARD,
    val assignment: FormationAssignmentStrategy = FormationAssignmentStrategy.ROLE_LAYERED,
    val flipFacing: Boolean = false,
)

fun SimulationContext.requestFormationGroupMove(
    actor: String,
    slotsByUnit: Map<String, Position>,
    midpoint: Position,
    cohortEscort: Boolean = false,
): GroupMoveRequest? = subWorldCoordinator.requestFormationGroupMove(actor, slotsByUnit, midpoint, cohortEscort)

fun SimulationContext.submitGroupPatrol(action: PatrolAction, plan: GroupMoveRequest): ActionResult =
    submitRecorded(action, plan)

fun SimulationContext.submitGroupRallyWait(action: RallyWaitAction, plan: GroupMoveRequest): ActionResult =
    submitRecorded(action, plan)

fun SimulationContext.submitCohortBatch(actions: List<Action>, group: GroupMoveRequest? = null): List<ActionResult> {
    if (actions.isEmpty()) return emptyList()
    if (readOnlyInput) return actions.map { ActionResult.Rejected(it.actionId, SimulationError("replay-readonly", "Read-only replay")) }
    val batchError = validateCohortBatchEnvelope(actions, group)
    if (batchError != null) {
        return actions.map { ActionResult.Rejected(it.actionId, batchError) }
    }
    val actor = actions[0].actorPlayerId
    val instanceToken = currentStepState.cohortMissions.allocateSubmissionBatchToken(actor)
    val effectiveGroup = group ?: buildImplicitCohortGroup(actor, actions)
    val out = ArrayList<ActionResult>(actions.size)
    val isImmediate = actions[0].atStep == null
    try {
        for (i in 0 until actions.size) {
            val act = actions[i]
            val useGroup = effectiveGroup != null && act.unitId in effectiveGroup.members &&
                (act is MoveAction || act is AttackMoveAction || act is PatrolAction || act is RallyWaitAction)
            val res = if (useGroup) {
                commands.submit(act, effectiveGroup, cohortBatchToken = instanceToken).also {
                    stepDiagnostics?.submitted(act, effectiveGroup, it)
                }
            } else {
                commands.submit(act, null, cohortBatchToken = instanceToken).also {
                    stepDiagnostics?.submitted(act, null, it)
                }
            }
            out.add(res)
        }
    } finally {
        if (isImmediate) {
            currentStepState.cohortMissions.sealBatchKey(actor, instanceToken, currentStepState)
        }
    }
    externalRecorder?.cohort(actions, group, out)
    return out
}

private fun cohortBatchIdOf(action: Action): String? = when (action) {
    is MoveAction -> action.cohortBatchId
    is AttackMoveAction -> action.cohortBatchId
    is PatrolAction -> action.cohortBatchId
    is RallyWaitAction -> action.cohortBatchId
    else -> null
}

private fun rallyApproachLinkIdOf(action: Action): String? = when (action) {
    is MoveAction -> action.rallyApproachLinkId?.takeIf { it.isNotBlank() }
    is AttackMoveAction -> action.rallyApproachLinkId?.takeIf { it.isNotBlank() }
    is RallyWaitAction -> action.rallyApproachLinkId?.takeIf { it.isNotBlank() }
    else -> null
}

private fun SimulationContext.validateCohortBatchEnvelope(
    actions: List<Action>,
    group: GroupMoveRequest?,
): SimulationError? {
    if (isClosed) return SimulationError("closed", "Simulation is closed")
    val scenario = currentScenario ?: return SimulationError("closed", "Simulation is closed")
    val first = actions[0]
    val expectedActor = first.actorPlayerId
    val actorPlayer = scenario.players.firstOrNull { it.playerId == expectedActor }
        ?: return SimulationError("unknown-actor", "Actor is not a declared player")
    if (matchRules.isMatchFinished) {
        return SimulationError("match-finished", "Match has already finished")
    }
    if (matchRules.isPlayerEliminated(expectedActor)) {
        return SimulationError("player-eliminated", "Player has been eliminated")
    }
    if (!actorPlayer.control.isCommandCapable) {
        return SimulationError("actor-not-controlled", "Player has no active control")
    }
    val expectedClass = first::class
    if (first !is MoveAction && first !is AttackMoveAction && first !is PatrolAction && first !is RallyWaitAction) {
        return SimulationError("invalid-cohort-batch", "Cohort batch only supports movement, patrol, and rally-wait orders")
    }
    val expectedAppend = when (first) {
        is MoveAction -> first.append
        is AttackMoveAction -> first.append
        is PatrolAction -> first.append
        is RallyWaitAction -> first.append
    }
    val expectedAtStep = first.atStep
    if (expectedAtStep != null && (expectedAtStep < 0 || (hasAdvanced && expectedAtStep <= stepIndex))) {
        return SimulationError("past-step", "Scheduled action must belong to a future step")
    }
    val expectedTier = (first as? RallyWaitAction)?.tier
    val expectedTimeout = (first as? RallyWaitAction)?.timeoutSteps
    val expectedRallyAnchor = (first as? RallyWaitAction)?.target
    val expectedExplicitBatch = cohortBatchIdOf(first)
    val expectedRallyApproachLink = rallyApproachLinkIdOf(first)
    if (group != null && (
            group.world !== world ||
                group.completedStep != stepIndex.takeIf { hasAdvanced } ||
                group.actor != expectedActor
            )
    ) {
        return SimulationError("stale-group-move", "Selection move no longer belongs to this action")
    }
    val mapW = scenario.map.widthTiles.toDouble() * scenario.map.tileWidth
    val mapH = scenario.map.heightTiles.toDouble() * scenario.map.tileHeight
    val seenUnits = HashSet<String>(actions.size * 2)
    val seenActionIds = HashSet<String>(actions.size * 2)
    for (i in 0 until actions.size) {
        val act = actions[i]
        if (act::class != expectedClass) {
            return SimulationError("mixed-cohort-batch", "Cohort batch cannot mix different action kinds")
        }
        if (act.actorPlayerId != expectedActor) {
            return SimulationError("mixed-cohort-actor", "Cohort batch actions must belong to a single player")
        }
        if (act.world !== activeWorldOrNull) {
            return SimulationError("stale-world", "Action belongs to a different world")
        }
        if (act.atStep != expectedAtStep) {
            return SimulationError("mixed-cohort-step", "Cohort batch actions must target the same execution step")
        }
        if (!SimulationContext.isValidActionId(act.actionId) || !seenActionIds.add(act.actionId)) {
            return SimulationError("invalid-id", "Duplicate or invalid action ID in cohort batch")
        }
        if (act.actionId in actionIds) {
            return SimulationError("duplicate-action", "Action ID has already been submitted")
        }
        if (!seenUnits.add(act.unitId)) {
            return SimulationError("duplicate-cohort-unit", "Cohort batch cannot target the same unit twice")
        }
        val actAppend = when (act) {
            is MoveAction -> act.append
            is AttackMoveAction -> act.append
            is PatrolAction -> act.append
            is RallyWaitAction -> act.append
            else -> false
        }
        if (actAppend != expectedAppend) {
            return SimulationError("mixed-cohort-append", "Cohort batch actions must share the same append mode")
        }
        if (cohortBatchIdOf(act) != expectedExplicitBatch) {
            return SimulationError("mixed-cohort-batch", "Cohort batch actions must share consistent batch identifiers")
        }
        if (rallyApproachLinkIdOf(act) != expectedRallyApproachLink) {
            return SimulationError("mixed-rally-link", "Cohort batch actions must share consistent rally approach link IDs")
        }
        val target = when (act) {
            is MoveAction -> act.target
            is AttackMoveAction -> act.target
            is PatrolAction -> act.target
            is RallyWaitAction -> act.target
            else -> null
        }
        if (target == null || !target.x.isFinite() || !target.y.isFinite()) {
            return SimulationError("invalid-target", "Target coordinates must be finite")
        }
        if (act !is PatrolAction && !com.rustedwarfare.reforge.core.sim.runtime.MapBounds.contains(mapW, mapH, target, 0.0)) {
            return SimulationError("invalid-target", "Target is outside the map")
        }
        val heading = when (act) {
            is MoveAction -> act.formationTargetHeading
            is AttackMoveAction -> act.formationTargetHeading
            is PatrolAction -> act.formationTargetHeading
            else -> null
        }
        if (heading != null && !heading.isFinite()) {
            return SimulationError("invalid-heading", "Formation target heading must be finite")
        }
        if (act is RallyWaitAction) {
            if (act.tier != expectedTier || act.timeoutSteps != expectedTimeout) {
                return SimulationError("mixed-rally-config", "Rally-wait batch actions must share tier and timeout")
            }
            if (act.timeoutSteps != null && act.timeoutSteps <= 0L) {
                return SimulationError("invalid-rally-timeout", "Rally timeout must be positive")
            }
            if (act.target != expectedRallyAnchor) {
                return SimulationError("mixed-rally-anchor", "Rally-wait batch actions must share the same rally anchor")
            }
        }
        if (group != null) {
            val matchesGroupTarget = group.click == target || group.formationSlotsByUnit[act.unitId] == target
            if (act.unitId !in group.members || !matchesGroupTarget) {
                return SimulationError("stale-group-move", "Selection move no longer belongs to this action")
            }
        }
        commands.preValidateCohortBatchUnit(act, actorPlayer, actAppend)?.let { return it }
    }
    return null
}

private fun SimulationContext.buildImplicitCohortGroup(
    actor: String,
    actions: List<Action>,
): GroupMoveRequest? {
    if (actions.size < 2) return null
    val first = actions[0]
    if (first is RallyWaitAction) {
        val escort = actions.any { (it as RallyWaitAction).cohortEscort }
        if (!escort) return null
        return requestGroupMove(actor, actions.map { it.unitId }, first.target, cohortEscort = true)
    }
    val slots = LinkedHashMap<String, Position>(actions.size * 2)
    var sumX = 0.0
    var sumY = 0.0
    var cohortEscort = false
    var anyFormationHeading = false
    var firstTarget: Position? = null
    var distinctTargets = false
    for (i in 0 until actions.size) {
        val act = actions[i]
        val pt = when (act) {
            is MoveAction -> {
                cohortEscort = cohortEscort || act.cohortEscort
                anyFormationHeading = anyFormationHeading || act.formationTargetHeading != null
                act.target
            }
            is AttackMoveAction -> {
                cohortEscort = cohortEscort || act.cohortEscort
                anyFormationHeading = anyFormationHeading || act.formationTargetHeading != null
                act.target
            }
            is PatrolAction -> {
                cohortEscort = cohortEscort || act.cohortEscort
                anyFormationHeading = anyFormationHeading || act.formationTargetHeading != null
                act.target
            }
            else -> return null
        }
        if (firstTarget == null) firstTarget = pt else if (firstTarget != pt) distinctTargets = true
        slots[act.unitId] = pt
        sumX += pt.x
        sumY += pt.y
    }
    if (!anyFormationHeading && !distinctTargets) return null
    val sortedIds = slots.keys.sorted()
    var canonicalSumX = 0.0
    var canonicalSumY = 0.0
    for (i in 0 until sortedIds.size) {
        val pt = slots.getValue(sortedIds[i])
        canonicalSumX += pt.x
        canonicalSumY += pt.y
    }
    val midpoint = Position(canonicalSumX / sortedIds.size, canonicalSumY / sortedIds.size)
    return requestFormationGroupMove(actor, slots, midpoint, cohortEscort)
}

internal fun Action.requiresMobileActor() = this is MoveAction || this is AttackMoveAction ||
    this is PatrolAction || this is RallyWaitAction || this is GuardAction || this is HoldPositionAction
