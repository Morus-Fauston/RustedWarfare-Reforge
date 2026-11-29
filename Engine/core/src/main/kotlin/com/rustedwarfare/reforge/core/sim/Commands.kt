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
