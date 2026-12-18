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

// The next candidate visits bucket keys in physical probe order, then members in list order.
// Re-inserting by unit registration alone changes navigation slots after moves or removals.
internal fun StateWriter.writeIndex(state: StepState) {
    val index = state.spatialIndex
    stream.boolean(index.lastRelaxBuildingGrid === state.buildingTerrain)
    stream.boolean(index.lastPhasingRefreshBuildingGrid === state.buildingTerrain)
    stream.double(index.lastRelaxDelta)
    stream.boolean(index.lastRelaxForceStrict)
    for ((layer, table) in index.buckets.withIndex()) {
        stream.double(index.maxHardRadius[layer])
        stream.double(index.maxBufferRadius[layer])
        stream.int(table.logicalCapacity)
        stream.int(table.size)
        table.visitSlots { slot, key, members ->
            stream.int(slot)
            stream.long(key)
            stream.list(members) { string(it.unitId) }
        }
    }
}

internal fun StateReader.readIndex(state: StepState) {
    val index = state.spatialIndex
    if (stream.boolean()) index.lastRelaxBuildingGrid = state.buildingTerrain
    if (stream.boolean()) index.lastPhasingRefreshBuildingGrid = state.buildingTerrain
    index.lastRelaxDelta = stream.double()
    index.lastRelaxForceStrict = stream.boolean()
    for ((layer, original) in index.buckets.withIndex()) {
        index.maxHardRadius[layer] = stream.double()
        index.maxBufferRadius[layer] = stream.double()
        val capacity = stream.int()
        require(capacity in 16..1_048_576 && capacity.countOneBits() == 1)
        val size = stream.int()
        require(size == original.size && size < capacity)
        val restored = LongObjectTable<ArrayList<MutableUnit>>(capacity)
        repeat(size) {
            val slot = stream.int()
            val key = stream.long()
            val members = checkNotNull(original[key])
            val ids = stream.list { string() }
            require(ids.size == members.size && ids.toSet() == members.mapTo(hashSetOf()) { it.unitId })
            members.clear()
            for (id in ids) members.add(state.units.getValue(id))
            restored.installSlot(slot, key, members)
        }
        original.forEachEntry { key, members -> require(restored[key] === members) }
        index.buckets[layer] = restored
    }
}

internal fun StateWriter.writeAudio(sound: SoundAuthority) {
    val current = sound.world === world
    stream.map(if (current) sound.consumed else emptyMap()) { id, step -> string(id); long(step) }
    stream.map(if (current) sound.serials else emptyMap()) { id, serial -> string(id); long(serial) }
}

internal fun StateReader.readAudio(sound: SoundAuthority) {
    sound.world = world
    sound.consumed.putAll(stream.map { string() to long() })
    sound.serials.putAll(stream.map { string() to long() })
}
