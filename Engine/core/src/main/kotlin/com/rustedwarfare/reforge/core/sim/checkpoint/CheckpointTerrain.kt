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

internal fun StateWriter.knowledge(snapshot: KnowledgeSnapshot) = knowledgeStates.write(snapshot) {
    string(it.playerId)
    long(it.revision)
    long(it.terrainRevision)
    for (index in it.cells.indices) {
        val cell = it.cellAt(index)
        val mask = it.layerBlockMaskAt(index)
        if (cell == KnowledgeCells.UNKNOWN && mask == 0.toByte()) continue
        int(index)
        writeCellKnowledge(cell)
        int(mask.toInt())
    }
    int(-1)
}

internal fun StateReader.knowledge(): KnowledgeSnapshot = knowledgeStates.read {
    val owner = string()
    val revision = long()
    val terrainRevision = long()
    val size = terrain.widthTiles * terrain.heightTiles
    val changes = ArrayList<KnowledgeCellChange>()
    var previous = -1
    while (true) {
        val index = int()
        if (index == -1) break
        require(index in (previous + 1) until size)
        changes.add(KnowledgeCellChange(index, KnowledgeCells.UNKNOWN, readCellKnowledge(), 0, int().toByte()))
        previous = index
    }
    KnowledgeSnapshot.owned(world.id, owner, terrain.widthTiles, terrain.heightTiles, revision,
        KnowledgeCells.unknown(size).replacing(changes), terrainRevision)
}

internal fun StateWriter.planning(value: PlanningTerrain) = terrains.write(value) {
    grids.add(it)
    long(gridId(it.terrainId))
    long(gridId(it.lastDeltaFromId))
    optional(it.lastDeltaCells) { cells -> list(cells.asList()) { index -> int(index) } }
    val links = generateSequence(it.deltaChain) { link -> link.previous }.toList().asReversed()
    list(links) { link ->
        long(gridId(link.fromTerrainId))
        list(link.changedCells.asList()) { index -> int(index) }
    }
    int(it.widthTiles)
    int(it.heightTiles)
    int(it.tileWidth)
    int(it.tileHeight)
    int(it.subdivision)
    int(it.blockedBits.size)
    list(it.blockedBits.words.asList()) { word -> long(word) }
    optional(it.fogState) { fog -> writeFogKnowledgeState(fog) }
}

internal fun StateReader.planning(): PlanningTerrain = terrains.read {
    val terrainId = gridId(long())
    val from = gridId(long())
    val delta = optional { list { int() }.toIntArray() }
    var head: TerrainDeltaLink? = null
    val count = int().also { require(it in 0..PlanningTerrain.MAX_DELTA_CHAIN_DEPTH) }
    repeat(count) { index ->
        head = TerrainDeltaLink(gridId(long()), list { int() }.toIntArray(), head, index + 1)
    }
    val width = int()
    val height = int()
    val tw = int()
    val th = int()
    val scale = int()
    val size = int()
    require(scale > 0 && width / scale == terrain.widthTiles && height / scale == terrain.heightTiles)
    require(size == terrain.widthTiles * terrain.heightTiles)
    val words = list { long() }.toLongArray()
    require(words.size == (size + 63) ushr 6)
    PlanningTerrain(width, height, tw, th, TopologyBitMask(size, words), scale,
        lastDeltaFromId = from, lastDeltaCells = delta, initialFogState = optional { readFogKnowledgeState() },
        deltaChain = head, terrainId = terrainId).also(grids::add)
}

// Write references after defining each terrain. An exclusion can reuse its parent grid,
// or point to the same child as a route search that was suspended several ticks ago.
internal fun StateWriter.writeExclusions() {
    var cursor = 0
    while (cursor < grids.size) {
        val entries = grids[cursor++].exclusionViews()
        stream.list(entries) { (cells, child) ->
            list(cells.sortedWith(compareBy({ it.first }, { it.second }))) { (x, y) -> int(x); int(y) }
            planning(child)
        }
    }
}

internal fun StateReader.readExclusions() {
    var cursor = 0
    while (cursor < grids.size) {
        val grid = grids[cursor++]
        val count = stream.int().also { require(it in 0..32) }
        repeat(count) {
            val cells = stream.list { int() to int() }.toSet()
            grid.bindExclusion(cells, planning())
        }
    }
}
