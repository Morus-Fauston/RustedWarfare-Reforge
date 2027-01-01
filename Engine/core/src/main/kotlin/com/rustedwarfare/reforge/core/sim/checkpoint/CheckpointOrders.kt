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
    stream.list(state.orders.entries) { entry ->
        writeAction(entry.action)
        optional(entry.group) { group(it) }
        optional(entry.batchToken) { string(it) }
        optional(entry.worldId) { string(it) }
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
    stream.list {
        state.orders.enqueue(readAction(), optional { group() }, optional { string() }, optional { string() })
    }
    state.playerActionRevisions.putAll(stream.map { string() to long() })
    state.queuedTaskGroups.putAll(stream.map { string() to group() })
    state.factoryRallyGroups.putAll(stream.map { string() to group() })
    state.factoryStagingGroups.putAll(stream.map { string() to group() })
}
