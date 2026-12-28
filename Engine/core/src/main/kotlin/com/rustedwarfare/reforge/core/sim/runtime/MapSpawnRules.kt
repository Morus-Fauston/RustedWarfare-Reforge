package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.economy.UnitRegistration
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats

internal fun StepState.populateMap(input: Scenario) {
    if (input.unitDefinitions.values.none { it.rules?.construction?.spawn != null }) return
    val map = input.map
    val center = Position(map.widthTiles * map.tileWidth * .5,map.heightTiles * map.tileHeight * .5)
    val starts = units.values.filter { it.alive && it.attachment == null && it.carriedBy == null }
        .sortedBy { it.unitId }.groupBy { it.ownerPlayerId }
    val active = input.players.filter { it.playerId in starts && !NeutralSeats.isAnyNeutral(it.playerId) }
    for (definition in input.unitDefinitions.values.sortedBy { it.id }) {
        val rule = definition.rules?.construction?.spawn ?: continue
        fun spawn(point: Position, owner: String = NeutralSeats.PASSIVE_ID) {
            if (map.validModPosition(point)) UnitRegistration.spawnModUnit(this,input,owner,definition.id,point,0.0)
        }
        when (rule) {
            "mapcenter_asneutral" -> spawn(center)
            "mapcenter_eachactiveteam" -> active.forEach { spawn(center,it.playerId) }
            "spawnpoint_eachactiveteam" -> for (player in active) {
                val initial = starts.getValue(player.playerId)
                val base = initial.firstOrNull { it.definition.isPickableStartingUnit } ?: initial.first()
                spawn(base.position,player.playerId)
            }
            "emptyresourcepools_asneutral", "emptyoroccupiedresourcepools_asneutral" -> {
                val occupied = units.values.filter { it.alive && it.definition.building != null }.mapTo(hashSetOf()) {
                    MapBounds.cell(it.position.x,map.tileWidth,map.widthTiles) to MapBounds.cell(it.position.y,map.tileHeight,map.heightTiles)
                }
                for (y in 0 until map.heightTiles) for (x in 0 until map.widthTiles) {
                    if (!map.isResourcePool(x,y) || rule == "emptyresourcepools_asneutral" && (x to y) in occupied) continue
                    spawn(Position((x + .5) * map.tileWidth,(y + .5) * map.tileHeight))
                }
            }
        }
    }
}
