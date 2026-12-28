package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.knowledge.AutomaticVisionState
import com.rustedwarfare.reforge.core.knowledge.QuantizedVisionSource
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.PlayableZoneRuntime
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.units.Transport

/** Disposable, immutable cache. Only checked in the existing vision pass. Never a source of visibility. */
internal class SightInputs(private val map: MapDefinition, state: StepState) {
    private class Sample(val birth: Long?, val cell: Long, val owner: String)
    private val samples = state.units.mapValues { (_, u) -> Sample(u.objectId, cell(u, state, map), u.ownerPlayerId) }

    fun matches(world: StepState, next: MapDefinition): Boolean =
        world.units.size == samples.size && next.playableZoneMask === map.playableZoneMask

    fun unchanged(unit: MutableUnit, state: StepState): Boolean {
        val sample = samples[unit.unitId] ?: return false
        return sample.birth == unit.objectId && sample.owner == unit.ownerPlayerId && sample.cell == cell(unit, state, map)
    }
}

private fun cell(unit: MutableUnit, state: StepState, map: MapDefinition): Long {
    if (unit.carriedBy != null || !unit.alive || unit.deathPending || unit.reclaimed ||
        PlayableZoneRuntime.isUnitDormant(unit, state.units, map)) return -1
    val pos = Transport.queryPosition(unit, map)
    if (!MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth, map.heightTiles.toDouble() * map.tileHeight, pos, 0.0)) return -1
    val x = MapBounds.cell(pos.x, map.tileWidth, map.widthTiles)
    val y = MapBounds.cell(pos.y, map.tileHeight, map.heightTiles)
    return (y.toLong() shl 32) or x.toLong()
}

/** Called only with the final committed views. Never infer an exposure from distance or a predicted footprint. */
internal fun ScriptEdgeEventTracker.committedSight(outer: StepState, state: StepState, worldId: String, map: MapDefinition?) {
    if (!watchesSight || map == null) return
    val views = state.automaticVisionSnapshots ?: return
    val vision = state.automaticVisionState ?: return
    val writable = checkNotNull(outer.dynamicRules.currentScriptBusStateOrNull()).editEdges()
    writable.sightCaches[worldId] = SightInputs(map, state)
    val world = writable.spotted.getOrPut(worldId) { HashMap() }
    for (index in triggers.indices) {
        val trigger = triggers[index]
        if (trigger.kind != TriggerKind.ON_UNIT_SPOTTED) continue
        val previous = world[index].orEmpty()
        val next = HashSet<Long>()
        val by = trigger.observer
        for (unit in state.units.values) {
            val cell = cell(unit, state, map)
            if (cell < 0) continue
            val x = cell.toInt()
            val y = (cell ushr 32).toInt()
            val player = vision.players.firstOrNull {
                it.playerId != unit.ownerPlayerId && matches(by, it, vision) && views[it.playerId]?.contains(x, y) == true
            } ?: continue
            val id = unit.objectId ?: continue
            next.add(id)
            if (id !in previous) enqueue(index, outer, unit, spotter(vision, state, player, x, y))
        }
        world[index] = next
    }
}

private fun matches(by: String?, player: Player, vision: AutomaticVisionState): Boolean = when {
    by == null -> true
    by.startsWith("team:") -> player.teamId == by.substring(5)
    by.startsWith("player:") -> player.playerId == by.substring(7)
    else -> player.playerId == by || player.teamId == by && vision.players.none { it.playerId == by }
}

/** Only attribute to a committed, covering source of the viewer or its sharing allies. Temporary vision has no unit. */
private fun spotter(vision: AutomaticVisionState, state: StepState, viewer: Player, x: Int, y: Int): MutableUnit? {
    val sources = vision.sourcesById ?: return null
    var best: MutableUnit? = null
    for ((id, source) in sources) {
        if (!id.startsWith("u:")) continue
        if (source.owner != viewer.playerId &&
            (!vision.sharing || viewer.teamId == null || vision.players.none { it.playerId == source.owner && it.teamId == viewer.teamId })) continue
        val line = y - source.topRow
        if (line !in 0 until source.rowCount) continue
        val span = source.spanAt(line)
        if (span == QuantizedVisionSource.EMPTY_SPAN || x !in (span shr 32).toInt()..span.toInt()) continue
        val scout = state.units[id.substring(2)] ?: continue
        if ((scout.objectId ?: continue) < (best?.objectId ?: Long.MAX_VALUE)) best = scout
    }
    return best
}
