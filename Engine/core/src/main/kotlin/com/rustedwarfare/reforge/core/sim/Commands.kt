package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

sealed interface Action {
    val actionId: String
    val actorPlayerId: String
    val unitId: String
    val world: WorldHandle
    val atStep: Long?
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
) : Action

data class SelectAction(
    override val actionId: String,
    override val actorPlayerId: String,
    override val unitId: String,
    override val world: WorldHandle,
    override val atStep: Long? = null,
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
) : Action

data class ReleaseRallyAction(
    override val actionId: String,
    override val actorPlayerId: String,
    val missionId: Long,
    override val world: WorldHandle,
    override val atStep: Long? = null,
    override val unitId: String = "",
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

fun SimulationContext.submitCohortBatch(actions: List<Action>, group: GroupMoveRequest? = null): List<ActionResult> {
    if (actions.isEmpty()) return emptyList()
    val batchId = if (actions.size > 1) "cohort-batch-${currentStepState.nextObjectId++}" else null
    val out = ArrayList<ActionResult>(actions.size)
    for (i in 0 until actions.size) {
        val tagged = when (val act = actions[i]) {
            is MoveAction -> if (act.cohortBatchId == null && batchId != null) act.copy(cohortBatchId = batchId) else act
            is AttackMoveAction -> if (act.cohortBatchId == null && batchId != null) act.copy(cohortBatchId = batchId) else act
            is PatrolAction -> if (act.cohortBatchId == null && batchId != null) act.copy(cohortBatchId = batchId) else act
            is RallyWaitAction -> if (act.cohortBatchId == null && batchId != null) act.copy(cohortBatchId = batchId) else act
            else -> act
        }
        val res = when {
            group != null && tagged is MoveAction -> submitGroupMove(tagged, group)
            group != null && tagged is AttackMoveAction -> submitGroupAttackMove(tagged, group)
            else -> submit(tagged)
        }
        out.add(res)
    }
    return out
}
