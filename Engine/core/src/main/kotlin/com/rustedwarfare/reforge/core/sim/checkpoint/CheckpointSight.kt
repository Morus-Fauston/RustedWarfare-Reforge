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

internal fun StateWriter.writeConstructionBlueprintPool(pool: ConstructionBlueprintPool) {
    stream.long(pool.revision)
    stream.long(pool.nextSequence)
    stream.list(pool.byId.values) { writeConstructionBlueprint(it) }
}

internal fun StateReader.readConstructionBlueprintPool(): ConstructionBlueprintPool {
    val revision = stream.long()
    val next = stream.long()
    val ordered = stream.list { readConstructionBlueprint() }
    return ConstructionBlueprintPool(revision, next, ordered.groupBy { it.ownerPlayerId }, ordered.associateBy { it.blueprintId })
}

internal fun StateWriter.writeDestroyedBuildingLog(log: DestroyedBuildingLog) {
    stream.long(log.revision)
    stream.long(log.nextSequence)
    stream.int(log.maxPerPlayer)
    stream.list(log.byId.values) { writeDestroyedBuildingRecord(it) }
}

internal fun StateReader.readDestroyedBuildingLog(): DestroyedBuildingLog {
    val revision = stream.long()
    val next = stream.long()
    val limit = stream.int()
    val ordered = stream.list { readDestroyedBuildingRecord() }
    return DestroyedBuildingLog(revision, next, limit, ordered.groupBy { it.ownerPlayerId }, ordered.associateBy { it.recordId })
}

internal fun StateWriter.writeSight(context: SimulationContext) {
    val state = context.currentStepState
    writeDiscoveries(state)
    stream.boolean(state.buildingTerrain != null)
    stream.long(state.fogBuildingGhosts.revision)
    stream.map(state.fogBuildingGhosts.byViewer) { viewer, memory ->
        string(viewer)
        list(memory.orderedStored.asList()) { writeStoredGhost(it) }
    }
    optional(context.knowledgeRules) { writeKnowledgeRules(it) }
    optional(state.knowledgeStores) { stores ->
        stream.list(stores.values) { knowledge(it.snapshot(world)) }
    }
    // Sources are those of the last committed vision update, not the current positions.
    optional(state.automaticVisionState) { vision ->
        stream.map(checkNotNull(state.automaticVisionSnapshots)) { player, view -> string(player); long(view.epoch) }
        stream.boolean(vision.sharing)
        stream.list(vision.players) { writePlayer(it) }
        stream.list(vision.quantizedSources) { writeQuantizedVisionSource(it) }
        optional(vision.sourcesById) { sources ->
            stream.map(sources.toSortedMap()) { id, source -> string(id); writeQuantizedVisionSource(source) }
        }
    }
}

internal fun StateReader.readSight(context: SimulationContext) {
    val state = context.currentStepState
    readDiscoveries(state)
    state.buildingTerrain = if (stream.boolean()) {
        BuildingTerrain.fromLive(terrain, PlayableZoneRuntime.activeUnitsForBuildingTerrain(terrain, state.units), null)
    } else null
    state.fogBuildingGhosts = FogBuildingGhostMemory(stream.long(), stream.map {
        val viewer = string()
        val ordered = list { readStoredGhost() }
        viewer to FogBuildingGhostMemory.ViewerMemory(ordered.associateBy { it.ghost.buildingUnitId },
            ordered.toTypedArray(), java.util.Collections.unmodifiableList(ordered.map { it.ghost }))
    })
    context.knowledgeRules = optional { readKnowledgeRules() }
    state.knowledgeStores?.values?.forEach { it.close() }
    state.knowledgeStores = optional {
        stream.list { knowledge() }.associate { snap ->
            val visible = snap.cells.indices.filter { snap.cellAt(it).visible }.toIntArray()
            snap.playerId to PlayerTerrainKnowledge(world, snap.playerId, snap.width, snap.height,
                checkNotNull(context.knowledgeRules), snap.ownedCells, snap.revision, visible, snap.terrainRevision, null, snap)
        }
    }
    val projection = optional {
        val geometry = VisionGeometry(world.id, terrain.widthTiles, terrain.heightTiles, terrain.tileWidth, terrain.tileHeight)
        val epochs = stream.map { string() to long() }
        val sharing = stream.boolean()
        val players = stream.list { readPlayer() }
        val sources = stream.list { readQuantizedVisionSource() }
        val indexed = optional { stream.map { string() to readQuantizedVisionSource() } }
        val raw = AutomaticVision.projectPreQuantized(null, geometry, 0L, players, sources, sharing, sourcesById = indexed)
        require(epochs.keys == raw.views.keys)
        val views = raw.views.mapValues { (id, view) ->
            VisionSnapshot.owned(world.id, id, epochs.getValue(id),
                checkNotNull(view.basicAreaRef), checkNotNull(view.effectiveAreaRef))
        }
        VisionProjection(raw.state, views)
    }
    state.automaticVisionState = projection?.state
    state.automaticVisionSnapshots = projection?.views
    state.buildingTerrain?.let {
        context.matchRules.updateBuildingCachesAfterCommit(
            BuildingCommit(it, state.buildingKnowledge, state.pendingBuildingDiscoveries))
    }
}
