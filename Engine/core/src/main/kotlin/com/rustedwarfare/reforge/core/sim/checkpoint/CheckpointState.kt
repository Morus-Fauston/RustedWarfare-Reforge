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
    var combatStates = stream.references<MutableCombat>()
    var projectiles = stream.references<MutableProjectile>()
    val grids = arrayListOf<PlanningTerrain>()
    var terrains = stream.references<PlanningTerrain>()
    var knowledgeStates = stream.references<KnowledgeSnapshot>()
    var passages = stream.references<PassageEntry>()
    val groups = stream.references<GroupMoveRequest>()
    inline fun <T : Any> optional(value: T?, block: (T) -> Unit) {
        stream.boolean(value != null)
        if (value != null) block(value)
    }

    private val maps = java.util.IdentityHashMap<MapDefinition, String>()
    private val terrainIds = mutableMapOf<Long, Long>()
    fun gridId(id: Long) = if (id == 0L) 0L else terrainIds.getOrPut(id) { terrainIds.size + 1L }
    fun writeMapIdentity(map: MapDefinition) = stream.string(maps.getOrPut(map) { map.authoritativeTerrainDigest() })

    fun resetWorldScopedRefs() {
        combatStates = stream.references()
        projectiles = stream.references()
        grids.clear()
        terrains = stream.references()
        knowledgeStates = stream.references()
        passages = stream.references()
        terrainIds.clear()
    }
}

internal class StateReader(
    val stream: CheckpointReader,
    val primaryTerrain: MapDefinition,
    val definitions: Map<String, UnitDefinition>,
    val subWorldMaps: Map<String, MapDefinition> = emptyMap(),
    val compiledScript: com.rustedwarfare.reforge.core.sim.script.CompiledMapScript? = null,
    val scriptEntry: String? = null,
    val scriptSources: Map<String, String> = emptyMap(),
) {
    var terrain: MapDefinition = primaryTerrain
    lateinit var plan: MovePlanning
    lateinit var world: WorldHandle
    var combatStates = stream.references<MutableCombat>()
    var projectiles = stream.references<MutableProjectile>()
    val grids = arrayListOf<PlanningTerrain>()
    var terrains = stream.references<PlanningTerrain>()
    var knowledgeStates = stream.references<KnowledgeSnapshot>()
    var passages = stream.references<PassageEntry>()
    val groups = stream.references<GroupMoveRequest>()
    inline fun <T : Any> optional(block: () -> T): T? = if (stream.boolean()) block() else null

    private val terrainHash by lazy { primaryTerrain.authoritativeTerrainDigest() }
    private val subWorldHashes by lazy { subWorldMaps.mapValues { (_, m) -> m.authoritativeTerrainDigest() } }
    private val dynamicTerrainHashes = java.util.IdentityHashMap<MapDefinition, String>()
    private val terrainIds = mutableMapOf<Long, Long>()
    fun gridId(id: Long) = if (id == 0L) 0L else terrainIds.getOrPut(id) { PlanningTerrain.allocateTerrainId() }

    private fun digestOf(map: MapDefinition): String =
        if (map === primaryTerrain) terrainHash
        else dynamicTerrainHashes.getOrPut(map) { map.authoritativeTerrainDigest() }

    fun readMapIdentity(): MapDefinition {
        val expected = stream.string()
        val active = terrain
        if (expected == digestOf(active)) return active
        if (active !== primaryTerrain && expected == terrainHash) return primaryTerrain
        for ((wid, swMap) in subWorldMaps) {
            if (expected == subWorldHashes[wid]) return swMap
        }
        throw IllegalArgumentException("Map terrain changed")
    }

    fun readSubWorldMapIdentity(worldId: String, defaultWorldId: String = Scenario.DEFAULT_SUB_WORLD_ID): MapDefinition {
        val expected = stream.string()
        val candidate = subWorldMaps[worldId] ?: if (worldId == defaultWorldId) primaryTerrain else null
        require(candidate != null) { "Missing sub-world map '$worldId'" }
        val actualHash = subWorldHashes[worldId] ?: candidate.authoritativeTerrainDigest()
        require(expected == actualHash) { "Sub-world '$worldId' terrain changed" }
        return candidate
    }

    fun resetWorldScopedRefs() {
        combatStates = stream.references()
        projectiles = stream.references()
        grids.clear()
        terrains = stream.references()
        knowledgeStates = stream.references()
        passages = stream.references()
        terrainIds.clear()
    }
}

internal fun CheckpointWriter.writeScenario(scenario: Scenario) = StateWriter(this).writeScenario(scenario)
internal fun CheckpointReader.readScenario(
    map: MapDefinition,
    definitions: Map<String, UnitDefinition>,
    subWorldMaps: Map<String, MapDefinition> = emptyMap(),
) = StateReader(this, map, definitions, subWorldMaps).readScenario()

/**
 * Bind a launch/replay to the raw static authoritative terrain, map objects, initial zones, and
 * reserved script hash slot, strictly independent of dynamic `PlayableZoneMask` runtime mutations
 * and local asset paths (`ENG-P039-006`).
 */
internal fun MapDefinition.authoritativeTerrainDigest(): String {
    val raw = if (playableZoneMask != null) withPlayableZoneMask(null) else this
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val row = java.nio.ByteBuffer.allocate(maxOf(16, raw.widthTiles * 8))
    row.putInt(raw.widthTiles).putInt(raw.heightTiles).putInt(raw.tileWidth).putInt(raw.tileHeight)
    digest.update(row.array(), 0, 16)
    val cursor: java.nio.Buffer = row
    val gids = raw.groundGids
    val grids = MovementType.entries.map { raw.blockingFor(it) }
    for (y in 0 until raw.heightTiles) {
        cursor.clear()
        for (x in 0 until raw.widthTiles) {
            var mask = 0
            for (grid in grids) mask = (mask shl 1) or grid.isBlocked(x, y).compareTo(false)
            mask = (mask shl 1) or raw.isWater(x, y).compareTo(false)
            mask = (mask shl 1) or raw.isLiquid(x, y).compareTo(false)
            mask = (mask shl 1) or raw.isCliff(x, y).compareTo(false)
            mask = (mask shl 1) or raw.isResourcePool(x, y).compareTo(false)
            mask = (mask shl 1) or raw.isBuildingBlocked(x, y).compareTo(false)
            row.putInt(mask).putInt(gids[y * raw.widthTiles + x])
        }
        digest.update(row.array(), 0, row.position())
    }
    val metadata = java.io.ByteArrayOutputStream()
    val output = CheckpointWriter(java.io.DataOutputStream(metadata))
    output.boolean(raw.isStrategicAiDisabled)
    output.list(raw.startingUnits) { unit ->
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
    output.list(raw.initialZoneNames) { string(it) }
    output.list(raw.mapObjects) { obj ->
        int(obj.uid)
        boolean(obj.name != null)
        obj.name?.let { string(it) }
        int(obj.kind.ordinal)
        list(obj.tags) { string(it) }
        writeMapObjectShapeRaw(obj.shape)
        map(obj.props.toSortedMap()) { k, v ->
            string(k)
            writeMapObjectPropRaw(v)
        }
    }
    // Reserved sorted scripts/*.rwcmd hash slot for B-wave forward alignment (0 entries in A-wave).
    output.int(0)
    digest.update(metadata.toByteArray())
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun CheckpointWriter.writeMapObjectShapeRaw(shape: MapObjectShape) {
    when (shape) {
        is MapObjectShape.Point -> { int(0); double(shape.x); double(shape.y); double(shape.rotation) }
        is MapObjectShape.Rect -> { int(1); double(shape.x); double(shape.y); double(shape.width); double(shape.height) }
        is MapObjectShape.Circle -> { int(2); double(shape.x); double(shape.y); double(shape.radius) }
        is MapObjectShape.Ellipse -> { int(3); double(shape.x); double(shape.y); double(shape.radiusX); double(shape.radiusY) }
        is MapObjectShape.Polygon -> { int(4); list(shape.points) { double(it.x); double(it.y) } }
        is MapObjectShape.Polyline -> { int(5); list(shape.points) { double(it.x); double(it.y) } }
    }
}

internal fun CheckpointReader.readMapObjectShapeRaw(): MapObjectShape {
    fun finite(): Double = double().also { require(it.isFinite()) { "Non-finite MapObjectShape coordinate" } }
    fun positive(): Double = double().also { require(it.isFinite() && it > 0.0) { "Non-positive MapObjectShape dimension" } }
    return when (int()) {
        0 -> MapObjectShape.Point(finite(), finite(), finite())
        1 -> MapObjectShape.Rect(finite(), finite(), positive(), positive())
        2 -> MapObjectShape.Circle(finite(), finite(), positive())
        3 -> MapObjectShape.Ellipse(finite(), finite(), positive(), positive())
        4 -> MapObjectShape.Polygon(
            list { MapObjectVertex(finite(), finite()) }.also {
                require(it.size >= 3) { "Polygon MapObjectShape requires at least 3 vertices" }
            },
        )
        5 -> MapObjectShape.Polyline(
            list { MapObjectVertex(finite(), finite()) }.also {
                require(it.size >= 2) { "Polyline MapObjectShape requires at least 2 vertices" }
            },
        )
        else -> throw IllegalArgumentException("Invalid MapObjectShape tag")
    }
}

private fun CheckpointWriter.writeMapObjectPropRaw(value: MapObjectPropValue) {
    when (value) {
        MapObjectPropValue.NullValue -> int(0)
        is MapObjectPropValue.BooleanValue -> { int(1); boolean(value.value) }
        is MapObjectPropValue.NumberValue -> { int(2); double(value.value) }
        is MapObjectPropValue.StringValue -> { int(3); string(value.value) }
        is MapObjectPropValue.ArrayValue -> { int(4); list(value.values) { writeMapObjectPropRaw(it) } }
        is MapObjectPropValue.ObjectValue -> {
            int(5)
            map(value.fields.toSortedMap()) { k, v -> string(k); writeMapObjectPropRaw(v) }
        }
    }
}
