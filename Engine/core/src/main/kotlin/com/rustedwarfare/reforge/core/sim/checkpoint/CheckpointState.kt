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

internal class StateWriter(val stream: CheckpointWriter, val definitions: Map<String, UnitDefinition> = emptyMap()) {
    lateinit var world: WorldHandle
    val combatStates = stream.references<MutableCombat>()
    val projectiles = stream.references<MutableProjectile>()
    val grids = arrayListOf<PlanningTerrain>()
    val terrains = stream.references<PlanningTerrain>()
    val knowledgeStates = stream.references<KnowledgeSnapshot>()
    val passages = stream.references<PassageEntry>()
    val groups = stream.references<GroupMoveRequest>()
    inline fun <T : Any> optional(value: T?, block: (T) -> Unit) {
        stream.boolean(value != null)
        if (value != null) block(value)
    }

    private val maps = java.util.IdentityHashMap<MapDefinition, String>()
    private val terrainIds = mutableMapOf<Long, Long>()
    fun gridId(id: Long) = if (id == 0L) 0L else terrainIds.getOrPut(id) { terrainIds.size + 1L }
    fun writeMapIdentity(map: MapDefinition) = stream.string(maps.getOrPut(map) { map.terrainDigest() })
}

internal class StateReader(
    val stream: CheckpointReader,
    val terrain: MapDefinition,
    val definitions: Map<String, UnitDefinition>,
) {
    lateinit var plan: MovePlanning
    lateinit var world: WorldHandle
    val combatStates = stream.references<MutableCombat>()
    val projectiles = stream.references<MutableProjectile>()
    val grids = arrayListOf<PlanningTerrain>()
    val terrains = stream.references<PlanningTerrain>()
    val knowledgeStates = stream.references<KnowledgeSnapshot>()
    val passages = stream.references<PassageEntry>()
    val groups = stream.references<GroupMoveRequest>()
    inline fun <T : Any> optional(block: () -> T): T? = if (stream.boolean()) block() else null

    private val terrainHash by lazy { terrain.terrainDigest() }
    private val terrainIds = mutableMapOf<Long, Long>()
    fun gridId(id: Long) = if (id == 0L) 0L else terrainIds.getOrPut(id) { PlanningTerrain.allocateTerrainId() }
    fun readMapIdentity(): MapDefinition {
        require(stream.string() == terrainHash) { "Map terrain changed" }
        return terrain
    }
}

internal fun CheckpointWriter.writeScenario(scenario: Scenario) = StateWriter(this).writeScenario(scenario)
internal fun CheckpointReader.readScenario(map: MapDefinition, definitions: Map<String, UnitDefinition>) =
    StateReader(this, map, definitions).readScenario()

/** Bind a launch to the actual movement and resource grid, independent of local asset paths. */
private fun MapDefinition.terrainDigest(): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val row = java.nio.ByteBuffer.allocate(maxOf(16, widthTiles * 8))
    row.putInt(widthTiles).putInt(heightTiles).putInt(tileWidth).putInt(tileHeight)
    digest.update(row.array(), 0, 16)
    val cursor: java.nio.Buffer = row
    val gids = groundGids
    val grids = MovementType.entries.map { blockingFor(it) }
    for (y in 0 until heightTiles) {
        cursor.clear()
        for (x in 0 until widthTiles) {
            var mask = 0
            for (grid in grids) mask = (mask shl 1) or grid.isBlocked(x, y).compareTo(false)
            mask = (mask shl 1) or isWater(x, y).compareTo(false)
            mask = (mask shl 1) or isLiquid(x, y).compareTo(false)
            mask = (mask shl 1) or isCliff(x, y).compareTo(false)
            mask = (mask shl 1) or isResourcePool(x, y).compareTo(false)
            mask = (mask shl 1) or isBuildingBlocked(x, y).compareTo(false)
            row.putInt(mask).putInt(gids[y * widthTiles + x])
        }
        digest.update(row.array(), 0, row.position())
    }
    val metadata = java.io.ByteArrayOutputStream()
    val output = CheckpointWriter(java.io.DataOutputStream(metadata))
    output.boolean(isStrategicAiDisabled)
    output.list(startingUnits) { unit ->
        string(unit.unitType)
        boolean(unit.team != null)
        unit.team?.let { string(it) }
        int(unit.col)
        int(unit.row)
        double(unit.worldX)
        double(unit.worldY)
        boolean(unit.variantType != null)
        unit.variantType?.let { string(it) }
        boolean(unit.isCustomUnit)
    }
    digest.update(metadata.toByteArray())
    return digest.digest().joinToString("") { "%02x".format(it) }
}
