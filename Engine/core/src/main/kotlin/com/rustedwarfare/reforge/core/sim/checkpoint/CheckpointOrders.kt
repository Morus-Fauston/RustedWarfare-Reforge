package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal fun StateWriter.group(value: GroupMoveRequest) = groups.write(value) { writeGroupMoveRequest(it) }
internal fun StateReader.group(): GroupMoveRequest = groups.read { readGroupMoveRequest() }

internal fun StateWriter.writeOrders(context: SimulationContext) {
    world = context.world
    val state = context.currentStepState
    stream.list(context.actionIds.sorted()) { string(it) }
    // Walk scheduled actions in execution order. Never enumerate identity-map buckets.
    stream.list(state.scheduledActions) { action ->
        writeAction(action)
        optional(state.scheduledActionGroups[action]) { group(it) }
        optional(state.scheduledActionBatchTokens[action]) { string(it) }
        optional(state.scheduledActionWorlds[action]) { string(it) }
    }
    stream.map(state.playerActionRevisions) { id, revision -> string(id); long(revision) }
    stream.map(state.queuedTaskGroups.toSortedMap()) { id, request -> string(id); group(request) }
    stream.map(state.factoryRallyGroups.toSortedMap()) { id, request -> string(id); group(request) }
    stream.map(state.factoryStagingGroups.toSortedMap()) { id, request -> string(id); group(request) }
}

internal fun StateReader.readOrders(context: SimulationContext) {
    world = context.world
    val state = context.currentStepState
    context.actionIds.addAll(stream.list { string() })
    state.scheduledActions.addAll(stream.list {
        val action = readAction()
        optional { group() }?.let { state.scheduledActionGroups[action] = it }
        optional { string() }?.let { state.scheduledActionBatchTokens[action] = it }
        optional { string() }?.let { state.scheduledActionWorlds[action] = it }
        action
    })
    state.playerActionRevisions.putAll(stream.map { string() to long() })
    state.queuedTaskGroups.putAll(stream.map { string() to group() })
    state.factoryRallyGroups.putAll(stream.map { string() to group() })
    state.factoryStagingGroups.putAll(stream.map { string() to group() })
}
