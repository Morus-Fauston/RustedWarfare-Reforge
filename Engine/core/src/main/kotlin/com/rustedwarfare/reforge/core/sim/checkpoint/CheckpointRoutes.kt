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

internal fun StateWriter.writeRoutes(value: StepState) {
    writeAuthorizedTerrainSpace(value.terrainSpace)
    stream.list(value.pendingFlowStart) { item -> stream.string(item) }
    stream.boolean(value.gateWorkDeferred)
    stream.map(value.passageTracker.toSortedMap()) { key, item -> stream.string(key); passage(item) }
    stream.boolean(value.landingsShortOfBudget)
    stream.map(value.landingSites) { key, item -> group(key); writeSharedLandingSites(item) }
}

internal fun StateReader.readRoutes(value: StepState) {
    value.terrainSpace = readAuthorizedTerrainSpace()
    value.pendingFlowStart = stream.list { stream.string() }.toCollection(OrderedIds())
    value.gateWorkDeferred = stream.boolean()
    value.passageTracker = stream.map { stream.string() to passage() }
    value.landingsShortOfBudget = stream.boolean()
    value.landingSites = stream.map { group() to readSharedLandingSites() }
}
