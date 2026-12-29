package com.rustedwarfare.reforge.core.sim.primitives
import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.script.TriggerKind
import com.rustedwarfare.reforge.core.content.rules

import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.SearchForkStateScrubber
import com.rustedwarfare.reforge.core.sim.runtime.returnResources
import com.rustedwarfare.reforge.core.sim.runtime.reserveResources
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import com.rustedwarfare.reforge.core.sim.tactics.UnitTaskQueue

/**
 * First-class built-in controller-less neutral system seats (`ADR-031` / `ENG-P040-001`):
 * - `neutral_passive` (alias `-3`): never proactively acquires or attacks targets, excluded from
 *   ordinary match win/elimination pivots, non-assimilable while passive, and atomically flips
 *   (individually or across its entire `neutral_group` in all sub-worlds) to `neutral_hostile`
 *   upon receiving any sourced direct, beam, or area/splash hit (including 0-damage shield/armor
 *   absorption and lethal hits).
 * - `neutral_hostile` (alias `-2`): excluded from ordinary match win/elimination pivots, treats
 *   all non-neutral players as hostile and automatically acquires and counter-attacks them.
 */
object NeutralSeats {
    const val PASSIVE_ID: String = "neutral_passive"
    const val HOSTILE_ID: String = "neutral_hostile"
    const val PASSIVE_ALIAS: String = "-3"
    const val HOSTILE_ALIAS: String = "-2"

    fun normalizeOwnerId(raw: String): String = when (raw) {
        PASSIVE_ALIAS -> PASSIVE_ID
        HOSTILE_ALIAS -> HOSTILE_ID
        else -> raw
    }

    fun isPassive(ownerId: String): Boolean =
        ownerId == PASSIVE_ID || ownerId == PASSIVE_ALIAS

    fun isHostile(ownerId: String): Boolean =
        ownerId == HOSTILE_ID || ownerId == HOSTILE_ALIAS

    fun isSystemNeutral(ownerId: String): Boolean =
        isPassive(ownerId) || isHostile(ownerId)

    fun isAnyNeutral(ownerId: String): Boolean =
        isSystemNeutral(ownerId) || ownerId.equals("neutral", ignoreCase = true)

    fun isDeclaredOrSystemOwner(ownerId: String, players: List<Player>): Boolean {
        val canonical = normalizeOwnerId(ownerId)
        if (isSystemNeutral(canonical)) return true
        for (i in players.indices) {
            if (players[i].playerId == canonical) return true
        }
        return false
    }

    fun resolveTeamId(ownerId: String, players: List<Player>): String? {
        val canonical = normalizeOwnerId(ownerId)
        if (isAnyNeutral(canonical)) return null
        for (i in players.indices) {
            if (players[i].playerId == canonical) return players[i].teamId
        }
        return null
    }

    /**
     * Triggers passive-to-hostile neutral provocation when [target] is currently `neutral_passive`
     * and received a sourced hit from [sourceOwnerId].
     *
     * Must be invoked BEFORE [target]'s death cleanup removes sidecar metadata so lethal hits
     * still atomically provoke every surviving passive member of [target]'s `neutral_group`
     * across all sub-worlds.
     */
    internal fun provokeOnSourcedHit(
        state: StepState,
        target: MutableUnit,
        sourceOwnerId: String?,
        players: List<Player>,
        scenario: Scenario?,
        attackerId: String? = null,
    ): List<String> {
        if (sourceOwnerId == null) return emptyList()
        val resolvedTarget = target.attachment?.let { binding ->
            SubWorldStateMount.findUnit(state, binding.parentId)?.takeIf { it.alive && !it.reclaimed && !it.deathPending }
        } ?: target
        if (!isPassive(resolvedTarget.ownerPlayerId)) return emptyList()
        val groupId = state.scriptSidecar.neutralGroupOf(resolvedTarget.unitId)
        fun provoke(unit: MutableUnit) {
            convertPassiveUnitToHostile(state, unit, players, scenario)
            state.scriptEdges?.emit(TriggerKind.ON_UNIT_AGGRO, state, unit, attackerId?.let(state.units::get))
        }
        val converted = ArrayList<String>(if (groupId == null) 1 else 4)
        if (groupId == null) {
            provoke(resolvedTarget)
            converted.add(resolvedTarget.unitId)
            return converted
        }
        val memberIds = state.scriptSidecar.membersOfNeutralGroup(groupId)
        val seen = HashSet<String>(memberIds.size * 2 + 2)
        // Always include the struck target first (even if this hit is lethal).
        if (seen.add(resolvedTarget.unitId)) {
            provoke(resolvedTarget)
            converted.add(resolvedTarget.unitId)
        }
        for (i in memberIds.indices) {
            val memberId = memberIds[i]
            if (!seen.add(memberId)) continue
            val member = SubWorldStateMount.findUnit(state, memberId) ?: continue
            if (!member.alive || member.reclaimed || member.deathPending) continue
            if (!isPassive(member.ownerPlayerId)) continue
            provoke(member)
            converted.add(memberId)
        }
        return converted
    }

    private fun convertPassiveUnitToHostile(
        state: StepState,
        unit: MutableUnit,
        players: List<Player>,
        scenario: Scenario?,
    ) {
        val unitWorldId = SubWorldStateMount.findUnitWorldId(state, unit.unitId)
        val unitState = if (state.subWorlds == null || unitWorldId == null || unitWorldId == state.activeSubWorldId) {
            state
        } else {
            checkNotNull(state.subWorlds)[unitWorldId]?.state ?: state
        }
        applyOwnerChangeInState(
            outerState = state,
            unitState = unitState,
            unit = unit,
            newOwnerId = HOSTILE_ID,
            players = players,
            scenario = scenario,
            clearMovementTasks = false,
        )
        state.pendingEvents += Event("neutral-provoked", unit.unitId)
    }

    /**
     * Authoritative ownership transition shared by `WorldPrimitives` `owner` and passive neutral
     * provocation. Keeps [MutableUnit] fields, [UnitSlots] player index, attachment children,
     * targeting locks, and sparse sidecar `neutralGroup` strictly consistent.
     */
    internal fun applyOwnerChangeInState(
        outerState: StepState,
        unitState: StepState,
        unit: MutableUnit,
        newOwnerId: String,
        players: List<Player>,
        scenario: Scenario?,
        clearMovementTasks: Boolean,
    ) {
        val canonicalOwner = normalizeOwnerId(newOwnerId)
        if (unit.definition.rules?.stay == true && !isAnyNeutral(canonicalOwner)) return
        val oldOwner = unit.ownerPlayerId
        fun transfer(subject: MutableUnit) {
            val ledger = outerState.productionLedger ?: return
            val replacement = scenario?.takeIf { subject.alive && !subject.reclaimed }
                ?.let { SearchForkStateScrubber.buildFactorySpecIfNeeded(subject,it) }
            outerState.productionLedger = ledger.transferFactory(subject.unitId,replacement)
        }
        val newTeam = resolveTeamId(canonicalOwner, players)
        if (oldOwner != canonicalOwner) {
            if (scenario != null) unitState.modBus?.revokeOrders(unitState,scenario,unit)
            unitState.returnResources(unit)
        }
        unit.ownerPlayerId = canonicalOwner
        if (oldOwner != canonicalOwner) {
            outerState.scriptEdges?.emit(TriggerKind.ON_UNIT_OWNER_CHANGED, outerState, unit)
            unitState.reserveResources(unit)
            unitState.modBus?.emit(unit,"teamChanged")
        }
        unit.ownerTeamId = newTeam
        unit.ownerTeamResolved = true
        unitState.slots.updatePlayerIndex(unit, players)

        if (!isPassive(canonicalOwner) && outerState.scriptSidecar.neutralGroupOf(unit.unitId) != null) {
            outerState.ensureMutableScriptSidecar().setNeutralGroup(unit.unitId, null)
        }
        if (oldOwner != canonicalOwner) {
            unit.clearOriginsForFork(clearProduction = true, clearScout = true)
            unit.birthRemaining = 0f
        }

        // Clear stale combat targeting and movement intent on ownership change.
        unit.attackCommand = null
        unit.tacticalCombatTargetId = null
        unit.sharedWeaponTargetId = null
        unit.lastAttackPathAttemptStep = null
        unit.clearWeaponTargets()
        if (clearMovementTasks) {
            unit.taskQueue = UnitTaskQueue()
            unit.cancelRoute(clearRequested = true)
            unitState.movePlanning.cancel(unit.unitId)
            unitState.pendingFlowStart.remove(unit.unitId)
        }

        // Carried units can themselves own cargo and mounts. Follow each ownership edge once.
        if (unit.attachmentIds.isNotEmpty() || !unit.transportState?.passengerIds.isNullOrEmpty()) {
            val pending = ArrayDeque<MutableUnit>()
            val visited = hashSetOf(unit.unitId)
            pending.addLast(unit)
            while (pending.isNotEmpty()) {
                val parent = pending.removeFirst()
                fun propagate(id: String, cargo: Boolean) {
                    val child = unitState.units[id] ?: return
                    if (child.attachment?.keptOwner != null || !visited.add(id)) return
                    val changed = child.ownerPlayerId != canonicalOwner
                    if (changed) {
                        if (scenario != null) unitState.modBus?.revokeOrders(unitState,scenario,child)
                        unitState.returnResources(child)
                    }
                    child.ownerPlayerId = canonicalOwner
                    if (changed) unitState.reserveResources(child)
                    if (changed) {
                        outerState.scriptEdges?.emit(TriggerKind.ON_UNIT_OWNER_CHANGED, outerState, child)
                        transfer(child)
                        unitState.modBus?.emit(child,"teamChanged")
                    }
                    child.ownerTeamId = newTeam
                    child.ownerTeamResolved = true
                    unitState.slots.updatePlayerIndex(child, players)
                    child.attackCommand = null
                    child.tacticalCombatTargetId = null
                    child.sharedWeaponTargetId = null
                    child.clearWeaponTargets()
                    if (cargo && !isPassive(canonicalOwner) && outerState.scriptSidecar.neutralGroupOf(id) != null)
                        outerState.ensureMutableScriptSidecar().setNeutralGroup(id, null)
                    if (cargo && changed) {
                        child.clearOriginsForFork(clearProduction = true, clearScout = true)
                        child.birthRemaining = 0f
                    }
                    pending.addLast(child)
                }
                for (id in parent.attachmentIds.values)
                    if (unitState.units[id]?.carriedBy != parent.unitId) propagate(id, false)
                if (parent.definition.transportSettings?.keepCargoTeam != true)
                    for (id in parent.transportState?.passengerIds.orEmpty()) propagate(id, true)
            }
        }

        // Scrub weapon/attack locks from other units in the same sub-world that are no longer hostile.
        if (oldOwner != canonicalOwner) {
            for (other in unitState.units.values) {
                if (other === unit) continue
                val producer = other.productionOrigin?.producerId?.let(unitState.units::get)
                if (producer != null && producer.ownerPlayerId != other.ownerPlayerId) {
                    other.clearOriginsForFork(clearProduction=true,clearScout=false)
                    other.birthRemaining = 0f
                }
                if (!other.alive) continue
                val becameFriendly = other.ownerPlayerId == canonicalOwner ||
                    (newTeam != null && other.ownerTeamId == newTeam)
                if (!becameFriendly) continue
                if (other.attackCommand?.targetUnitId == unit.unitId) other.attackCommand = null
                if (other.tacticalCombatTargetId == unit.unitId) other.tacticalCombatTargetId = null
                if (other.sharedWeaponTargetId == unit.unitId) other.sharedWeaponTargetId = null
                if (other.combat?.targetId == unit.unitId) other.combat?.targetId = null
                other.namedWeaponSlots?.let { slots ->
                    for (si in slots.indices) {
                        if (slots[si].targetId == unit.unitId) slots[si].targetId = null
                    }
                }
            }
        }

        if (unit.alive && !unit.reclaimed && unit.carriedBy == null) {
            unitState.spatialIndex.relocate(unit)
        }
        if (oldOwner != canonicalOwner) transfer(unit)
        // Ensure scenario reference is retained for future extension without unused-parameter warnings.
        if (scenario != null && unit.alive && unit.definition.building != null) {
            unitState.buildingTerrain?.let { prev ->
                unitState.buildingTerrain = com.rustedwarfare.reforge.core.sim.runtime.BuildingTerrain.fromLive(
                    scenario.mapForWorld(unit.worldId),
                    com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime.activeUnitsForBuildingTerrain(
                        scenario.mapForWorld(unit.worldId),
                        unitState.units,
                    ),
                    prev,
                )
            }
        }
    }
}
