package com.rustedwarfare.reforge.core.content

import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections

/** Normalized visual layer kind drawn in fixed bottom-to-top order on the client. */
enum class MapVisualLayerKind {
    GROUND,
    GROUND_DETAILS,
    GROUND_DETAILS_2,
    ITEMS,
}

/** Immutable visual tile layer; cell values preserve Tiled's top 3 flip/rotate bits. */
class MapVisualLayer(
    val name: String,
    val kind: MapVisualLayerKind,
    rawGids: IntArray,
) {
    private val gids = rawGids.copyOf()
    val cellCount: Int get() = gids.size
    val rawGids: IntArray get() = gids.copyOf()

    fun rawGidAt(index: Int): Int = gids[index]

    fun cleanGidAt(index: Int): Int = GroundRules.stripFlipFlags(gids[index])

    fun flipFlagsAt(index: Int): Int = GroundRules.flipFlags(gids[index])
}

/** Unit metadata declared on a tileset tile (e.g. units.tsx or misc.tsx). */
data class TileUnitMetadata(
    val unitType: String,
    val team: String? = null,
    val variantType: String? = null,
    val isCustomUnit: Boolean = false,
)

/** Immutable map-declared starting unit extracted from Ground / Items / Units layers. */
data class MapStartingUnit(
    val unitType: String,
    val team: String?,
    val col: Int,
    val row: Int,
    val worldX: Double,
    val worldY: Double,
    val variantType: String? = null,
    val isCustomUnit: Boolean = false,
)

/** Immutable sparse runtime tile patch cell carrying multi-layer visual GIDs and baked 10-bit semantics (`ENG-P040-002`). */
data class TileCellDelta(
    val col: Int,
    val row: Int,
    val groundGid: Int,
    val detailsGid: Int,
    val details2Gid: Int,
    val itemsGid: Int,
    val semantics: Short,
)

/** Basic metadata parsed from <objectgroup name="Triggers"> map_info objects. */
class MapTriggerInfo(
    val mapType: String? = null,
    val fog: String? = null,
    properties: Map<String, String> = emptyMap(),
    ignoredObjectCount: Int = 0,
) {
    val properties: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(properties))
    val ignoredObjectCount: Int = ignoredObjectCount.coerceAtLeast(0)
}

class MapDefinition private constructor(
    val widthTiles: Int,
    val heightTiles: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val tileSets: List<TileSetDefinition>,
    private val gids: IntArray,
    private val rawStaticBlocking: BlockingGrid,
    val blocking: BlockingGrid,
    internal val waterObstacles: Set<Pair<Int, Int>>,
    val visualLayers: List<MapVisualLayer>,
    private val staticWaterOverride: BlockingGrid?,
    private val staticHoverOverride: BlockingGrid?,
    private val staticOverCliffOverride: BlockingGrid?,
    private val staticOverCliffWaterOverride: BlockingGrid?,
    private val resourcePools: BooleanArray?,
    private val buildingBlockedCells: BooleanArray?,
    private val waterCells: BooleanArray?,
    private val nativeLiquidCells: BooleanArray?,
    private val cliffCells: BooleanArray?,
    val startingUnits: List<MapStartingUnit>,
    val triggerInfo: MapTriggerInfo,
    val ignoredDiagnostics: List<String>,
    val mapProperties: Map<String, String>,
    val backgroundColor: String?,
    val mapObjects: List<MapObjectDefinition>,
    val initialZoneNames: List<String>,
    val playableZoneMask: PlayableZoneMask?,
    val isStrategicAiDisabled: Boolean,
    val tileDeltaRevision: Long = 0L,
    val scriptSources: Map<String, String> = emptyMap(),
    @Suppress("UNUSED_PARAMETER") sharedStaticMarker: Boolean,
) {
    var lobby: MapLobby = MapLobby()
        internal set
    var scriptHazards: List<com.rustedwarfare.reforge.core.sim.script.ScriptHazard> = emptyList()
        internal set
    private val cellCount: Long = widthTiles.toLong() * heightTiles.toLong()

    private val mapObjectsByName: Map<String, MapObjectDefinition> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (mapObjects.isEmpty()) emptyMap()
        else {
            val map = LinkedHashMap<String, MapObjectDefinition>(mapObjects.size * 2)
            for (obj in mapObjects) {
                val n = obj.name
                if (!n.isNullOrBlank()) map[n] = obj
            }
            Collections.unmodifiableMap(map)
        }
    }

    fun findMapObjectByName(name: String): MapObjectDefinition? = mapObjectsByName[name]

    constructor(
        widthTiles: Int,
        heightTiles: Int,
        tileWidth: Int,
        tileHeight: Int,
        tileSets: List<TileSetDefinition>,
        groundGids: IntArray,
        blocking: BlockingGrid,
        waterObstacles: Set<Pair<Int, Int>> = emptySet(),
        visualLayers: List<MapVisualLayer> = emptyList(),
        waterBlockingOverride: BlockingGrid? = null,
        hoverBlockingOverride: BlockingGrid? = null,
        overCliffBlockingOverride: BlockingGrid? = null,
        overCliffWaterBlockingOverride: BlockingGrid? = null,
        resourcePoolsOverride: BooleanArray? = null,
        buildingBlockedOverride: BooleanArray? = null,
        waterCellsOverride: BooleanArray? = null,
        nativeLiquidCellsOverride: BooleanArray? = null,
        cliffCellsOverride: BooleanArray? = null,
        startingUnits: List<MapStartingUnit> = emptyList(),
        triggerInfo: MapTriggerInfo = MapTriggerInfo(),
        ignoredDiagnostics: List<String> = emptyList(),
        mapProperties: Map<String, String> = emptyMap(),
        backgroundColor: String? = null,
        mapObjects: List<MapObjectDefinition> = emptyList(),
        initialZoneNames: List<String> = emptyList(),
        playableZoneMaskOverride: PlayableZoneMask? = null,
        scriptSources: Map<String, String> = emptyMap(),
    ) : this(
        widthTiles = widthTiles,
        heightTiles = heightTiles,
        tileWidth = tileWidth,
        tileHeight = tileHeight,
        tileSets = Collections.unmodifiableList(ArrayList(tileSets)),
        gids = IntArray(groundGids.size) { GroundRules.stripFlipFlags(groundGids[it]) },
        rawStaticBlocking = blocking,
        blocking = resolveOpeningBlocking(
            widthTiles, heightTiles, tileWidth, tileHeight, mapObjects, initialZoneNames, blocking, playableZoneMaskOverride,
        ),
        waterObstacles = if (waterObstacles.isEmpty()) emptySet() else Collections.unmodifiableSet(LinkedHashSet(waterObstacles)),
        visualLayers = Collections.unmodifiableList(
            if (visualLayers.isNotEmpty()) ArrayList(visualLayers)
            else listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, groundGids)),
        ),
        staticWaterOverride = waterBlockingOverride,
        staticHoverOverride = hoverBlockingOverride,
        staticOverCliffOverride = overCliffBlockingOverride,
        staticOverCliffWaterOverride = overCliffWaterBlockingOverride,
        resourcePools = resourcePoolsOverride?.copyOf(),
        buildingBlockedCells = buildingBlockedOverride?.copyOf(),
        waterCells = waterCellsOverride?.copyOf(),
        nativeLiquidCells = nativeLiquidCellsOverride?.copyOf(),
        cliffCells = cliffCellsOverride?.copyOf(),
        startingUnits = Collections.unmodifiableList(ArrayList(startingUnits)),
        triggerInfo = triggerInfo,
        ignoredDiagnostics = Collections.unmodifiableList(ArrayList(ignoredDiagnostics)),
        mapProperties = Collections.unmodifiableMap(LinkedHashMap(mapProperties)),
        backgroundColor = backgroundColor,
        mapObjects = Collections.unmodifiableList(ArrayList(mapObjects)),
        initialZoneNames = Collections.unmodifiableList(ArrayList(initialZoneNames)),
        playableZoneMask = playableZoneMaskOverride
            ?: PlayableZoneMask.fromInitialZones(widthTiles, heightTiles, tileWidth, tileHeight, mapObjects, initialZoneNames),
        isStrategicAiDisabled = parseStrategicAiDisabled(triggerInfo.properties, mapProperties),
        scriptSources = if (scriptSources.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(scriptSources)),
        sharedStaticMarker = true,
    ) {
        // Validate only caller-supplied visualLayers here so empty visualLayers keeps delegating
        // groundGids dimension mismatches to ScenarioValidation ("invalid-map").
        val explicitLayers = visualLayers
        for (layer in explicitLayers) {
            require(layer.cellCount.toLong() == cellCount) {
                "Visual layer '${layer.name}' cell count does not match map"
            }
        }
        for (grid in listOfNotNull(waterBlockingOverride, hoverBlockingOverride, overCliffBlockingOverride, overCliffWaterBlockingOverride)) {
            require(grid.widthTiles == widthTiles && grid.heightTiles == heightTiles) {
                "Override BlockingGrid dimensions must match map"
            }
        }
        resourcePools?.let { require(it.size.toLong() == cellCount) { "resourcePoolsOverride size must match map" } }
        buildingBlockedCells?.let { require(it.size.toLong() == cellCount) { "buildingBlockedOverride size must match map" } }
        waterCells?.let { require(it.size.toLong() == cellCount) { "waterCellsOverride size must match map" } }
        nativeLiquidCells?.let { require(it.size.toLong() == cellCount) { "nativeLiquidCellsOverride size must match map" } }
        cliffCells?.let { require(it.size.toLong() == cellCount) { "cliffCellsOverride size must match map" } }
    }

    val groundGids: IntArray get() = gids.copyOf()

    private var dynamicBaseMap: MapDefinition? = null
    private var dynamicAddedCells: Set<Pair<Int, Int>> = emptySet()

    /**
     * Returns an immutable copy adding live building / dynamic obstacles while sharing all immutable
     * static terrain arrays, visual layers, and overrides by reference (`ENG-P023-001` H-03).
     */
    fun withDynamicObstacles(extraObstacles: Set<Pair<Int, Int>>): MapDefinition {
        if (extraObstacles.isEmpty()) return this
        val immutableExtra = Collections.unmodifiableSet(LinkedHashSet(extraObstacles))
        val combinedLand = blocking.withExtraBlocked(immutableExtra)
        val combinedWaterObs = if (this.waterObstacles.isEmpty()) {
            immutableExtra
        } else {
            Collections.unmodifiableSet(LinkedHashSet<Pair<Int, Int>>(this.waterObstacles.size + immutableExtra.size).apply {
                addAll(this@MapDefinition.waterObstacles)
                addAll(immutableExtra)
            })
        }
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = tileWidth,
            tileHeight = tileHeight,
            tileSets = tileSets,
            gids = gids,
            rawStaticBlocking = rawStaticBlocking,
            blocking = combinedLand,
            waterObstacles = combinedWaterObs,
            visualLayers = visualLayers,
            staticWaterOverride = staticWaterOverride,
            staticHoverOverride = staticHoverOverride,
            staticOverCliffOverride = staticOverCliffOverride,
            staticOverCliffWaterOverride = staticOverCliffWaterOverride,
            resourcePools = resourcePools,
            buildingBlockedCells = buildingBlockedCells,
            waterCells = waterCells,
            nativeLiquidCells = nativeLiquidCells,
            cliffCells = cliffCells,
            startingUnits = startingUnits,
            triggerInfo = triggerInfo,
            ignoredDiagnostics = ignoredDiagnostics,
            mapProperties = mapProperties,
            backgroundColor = backgroundColor,
            mapObjects = mapObjects,
            initialZoneNames = initialZoneNames,
            playableZoneMask = playableZoneMask,
            isStrategicAiDisabled = isStrategicAiDisabled,
            tileDeltaRevision = tileDeltaRevision,
            scriptSources = scriptSources,
            sharedStaticMarker = true,
        ).also { derived ->
            derived.dynamicBaseMap = this
            derived.dynamicAddedCells = immutableExtra
        }
    }

    /**
     * Returns a derived [MapDefinition] applying [nextMask] on top of the original immutable
     * terrain while sharing all tile arrays, visual layers, and metadata by reference (`ENG-P039-005`).
     */
    fun withPlayableZoneMask(nextMask: PlayableZoneMask?): MapDefinition {
        if (nextMask == playableZoneMask) return this
        val maskBlockedLand = if (nextMask != null && !nextMask.isFullOpen) {
            rawStaticBlocking.withNonPlayableBlocked(nextMask)
        } else {
            rawStaticBlocking
        }
        val effectiveLand = if (dynamicAddedCells.isNotEmpty()) {
            maskBlockedLand.withExtraBlocked(dynamicAddedCells)
        } else {
            maskBlockedLand
        }
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = tileWidth,
            tileHeight = tileHeight,
            tileSets = tileSets,
            gids = gids,
            rawStaticBlocking = rawStaticBlocking,
            blocking = effectiveLand,
            waterObstacles = waterObstacles,
            visualLayers = visualLayers,
            staticWaterOverride = staticWaterOverride,
            staticHoverOverride = staticHoverOverride,
            staticOverCliffOverride = staticOverCliffOverride,
            staticOverCliffWaterOverride = staticOverCliffWaterOverride,
            resourcePools = resourcePools,
            buildingBlockedCells = buildingBlockedCells,
            waterCells = waterCells,
            nativeLiquidCells = nativeLiquidCells,
            cliffCells = cliffCells,
            startingUnits = startingUnits,
            triggerInfo = triggerInfo,
            ignoredDiagnostics = ignoredDiagnostics,
            mapProperties = mapProperties,
            backgroundColor = backgroundColor,
            mapObjects = mapObjects,
            initialZoneNames = initialZoneNames,
            playableZoneMask = nextMask,
            isStrategicAiDisabled = isStrategicAiDisabled,
            tileDeltaRevision = tileDeltaRevision,
            scriptSources = scriptSources,
            sharedStaticMarker = true,
        )
    }

    /**
     * Returns a derived [MapDefinition] applying sparse runtime [deltas] on top of this base map,
     * rebaking visual layers and all 10-bit movement/building/resource semantics while preserving
     * [playableZoneMask] and [dynamicAddedCells] (`ENG-P040-002`).
     */
    fun withTileDeltas(deltas: Collection<TileCellDelta>, revision: Long): MapDefinition {
        if (deltas.isEmpty() && revision == tileDeltaRevision) return this
        val total = widthTiles * heightTiles
        val nextGids = gids.copyOf()
        val layerArrays = LinkedHashMap<MapVisualLayerKind, IntArray>(4)
        val layerNames = LinkedHashMap<MapVisualLayerKind, String>(4)
        for (layer in visualLayers) {
            layerArrays[layer.kind] = layer.rawGids
            layerNames[layer.kind] = layer.name
        }
        val groundArr = layerArrays.getOrPut(MapVisualLayerKind.GROUND) { nextGids.copyOf() }
        layerNames.putIfAbsent(MapVisualLayerKind.GROUND, "Ground")

        val landArr = BooleanArray(total) { i -> rawStaticBlocking.isBlocked(i % widthTiles, i / widthTiles) }
        val waterArr = BooleanArray(total) { i ->
            val c = i % widthTiles
            val r = i / widthTiles
            staticWaterOverride?.isBlocked(c, r) ?: tileSets.waterBlocked(gids.getOrNull(i) ?: 0)
        }
        val hoverArr = BooleanArray(total) { i ->
            val c = i % widthTiles
            val r = i / widthTiles
            staticHoverOverride?.isBlocked(c, r) ?: GroundRules.blocked(tileSets, gids.getOrNull(i) ?: 0, MovementType.HOVER)
        }
        val overCliffArr = BooleanArray(total) { i ->
            val c = i % widthTiles
            val r = i / widthTiles
            staticOverCliffOverride?.isBlocked(c, r) ?: GroundRules.blocked(tileSets, gids.getOrNull(i) ?: 0, MovementType.OVER_CLIFF)
        }
        val overCliffWaterArr = BooleanArray(total) { i ->
            val c = i % widthTiles
            val r = i / widthTiles
            staticOverCliffWaterOverride?.isBlocked(c, r)
                ?: GroundRules.blocked(tileSets, gids.getOrNull(i) ?: 0, MovementType.OVER_CLIFF_WATER)
        }
        val poolArr = resourcePools?.copyOf() ?: BooleanArray(total) { i -> GroundRules.resourcePool(tileSets, gids.getOrNull(i) ?: 0) }
        val bldBlkArr = buildingBlockedCells?.copyOf() ?: BooleanArray(total) { i -> GroundRules.buildingBlocked(tileSets, gids.getOrNull(i) ?: 0) }
        val waterCellArr = waterCells?.copyOf() ?: BooleanArray(total) { i -> GroundRules.liquid(tileSets, gids.getOrNull(i) ?: 0) }
        val nativeLiqArr = nativeLiquidCells?.copyOf() ?: BooleanArray(total) { i -> GroundRules.nativeLiquid(tileSets, gids.getOrNull(i) ?: 0) }
        val cliffArr = cliffCells?.copyOf() ?: BooleanArray(total) { i -> GroundRules.cliff(tileSets, gids.getOrNull(i) ?: 0) }

        for (d in deltas) {
            if (d.col !in 0 until widthTiles || d.row !in 0 until heightTiles) continue
            val idx = d.row * widthTiles + d.col
            groundArr[idx] = d.groundGid
            nextGids[idx] = GroundRules.stripFlipFlags(d.groundGid)
            if (d.detailsGid != 0 || MapVisualLayerKind.GROUND_DETAILS in layerArrays) {
                val arr = layerArrays.getOrPut(MapVisualLayerKind.GROUND_DETAILS) { IntArray(total) }
                layerNames.putIfAbsent(MapVisualLayerKind.GROUND_DETAILS, "GroundDetails")
                arr[idx] = d.detailsGid
            }
            if (d.details2Gid != 0 || MapVisualLayerKind.GROUND_DETAILS_2 in layerArrays) {
                val arr = layerArrays.getOrPut(MapVisualLayerKind.GROUND_DETAILS_2) { IntArray(total) }
                layerNames.putIfAbsent(MapVisualLayerKind.GROUND_DETAILS_2, "GroundDetails2")
                arr[idx] = d.details2Gid
            }
            if (d.itemsGid != 0 || MapVisualLayerKind.ITEMS in layerArrays) {
                val arr = layerArrays.getOrPut(MapVisualLayerKind.ITEMS) { IntArray(total) }
                layerNames.putIfAbsent(MapVisualLayerKind.ITEMS, "Items")
                arr[idx] = d.itemsGid
            }
            val bits = d.semantics.toInt() and 0xFFFF
            landArr[idx] = (bits and TilesBinCodec.SEM_LAND_BLOCKED) != 0
            waterArr[idx] = (bits and TilesBinCodec.SEM_WATER_BLOCKED) != 0
            hoverArr[idx] = (bits and TilesBinCodec.SEM_HOVER_BLOCKED) != 0
            overCliffArr[idx] = (bits and TilesBinCodec.SEM_OVER_CLIFF_BLOCKED) != 0
            overCliffWaterArr[idx] = (bits and TilesBinCodec.SEM_OVER_CLIFF_WATER_BLOCKED) != 0
            poolArr[idx] = (bits and TilesBinCodec.SEM_RESOURCE_POOL) != 0
            bldBlkArr[idx] = (bits and TilesBinCodec.SEM_BUILDING_BLOCKED) != 0
            waterCellArr[idx] = (bits and TilesBinCodec.SEM_WATER_CELL) != 0
            nativeLiqArr[idx] = (bits and TilesBinCodec.SEM_NATIVE_LIQUID_CELL) != 0
            cliffArr[idx] = (bits and TilesBinCodec.SEM_CLIFF_CELL) != 0
        }

        val orderedKinds = listOf(
            MapVisualLayerKind.GROUND,
            MapVisualLayerKind.GROUND_DETAILS,
            MapVisualLayerKind.GROUND_DETAILS_2,
            MapVisualLayerKind.ITEMS,
        )
        val nextVisualLayers = ArrayList<MapVisualLayer>(layerArrays.size)
        for (kind in orderedKinds) {
            val arr = layerArrays[kind] ?: continue
            nextVisualLayers.add(MapVisualLayer(layerNames[kind] ?: kind.name, kind, arr))
        }
        val nextRawLand = BlockingGrid(widthTiles, heightTiles, landArr)
        val maskedLand = if (playableZoneMask != null && !playableZoneMask.isFullOpen) {
            nextRawLand.withNonPlayableBlocked(playableZoneMask)
        } else nextRawLand
        val effectiveLand = if (dynamicAddedCells.isNotEmpty()) maskedLand.withExtraBlocked(dynamicAddedCells) else maskedLand
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = tileWidth,
            tileHeight = tileHeight,
            tileSets = tileSets,
            gids = nextGids,
            rawStaticBlocking = nextRawLand,
            blocking = effectiveLand,
            waterObstacles = waterObstacles,
            visualLayers = Collections.unmodifiableList(nextVisualLayers),
            staticWaterOverride = BlockingGrid(widthTiles, heightTiles, waterArr),
            staticHoverOverride = BlockingGrid(widthTiles, heightTiles, hoverArr),
            staticOverCliffOverride = BlockingGrid(widthTiles, heightTiles, overCliffArr),
            staticOverCliffWaterOverride = BlockingGrid(widthTiles, heightTiles, overCliffWaterArr),
            resourcePools = poolArr,
            buildingBlockedCells = bldBlkArr,
            waterCells = waterCellArr,
            nativeLiquidCells = nativeLiqArr,
            cliffCells = cliffArr,
            startingUnits = startingUnits,
            triggerInfo = triggerInfo,
            ignoredDiagnostics = ignoredDiagnostics,
            mapProperties = mapProperties,
            backgroundColor = backgroundColor,
            mapObjects = mapObjects,
            initialZoneNames = initialZoneNames,
            playableZoneMask = playableZoneMask,
            isStrategicAiDisabled = isStrategicAiDisabled,
            tileDeltaRevision = revision,
            scriptSources = scriptSources,
            sharedStaticMarker = true,
        )
    }

    companion object {
        private fun resolveOpeningBlocking(
            widthTiles: Int,
            heightTiles: Int,
            tileWidth: Int,
            tileHeight: Int,
            mapObjects: List<MapObjectDefinition>,
            initialZoneNames: List<String>,
            baseBlocking: BlockingGrid,
            playableZoneMaskOverride: PlayableZoneMask?,
        ): BlockingGrid {
            val resolvedMask = playableZoneMaskOverride
                ?: PlayableZoneMask.fromInitialZones(widthTiles, heightTiles, tileWidth, tileHeight, mapObjects, initialZoneNames)
            return if (resolvedMask != null && !resolvedMask.isFullOpen) {
                baseBlocking.withNonPlayableBlocked(resolvedMask)
            } else {
                baseBlocking
            }
        }

        private fun parseStrategicAiDisabled(triggerProps: Map<String, String>, mapProps: Map<String, String>): Boolean {
            fun findDisableAi(props: Map<String, String>): String? =
                props.entries.firstOrNull { (k, _) ->
                    val trimmed = k.trim()
                    trimmed.equals("disableAi", ignoreCase = true) || trimmed.equals("disable_ai", ignoreCase = true)
                }?.value

            val raw = findDisableAi(triggerProps) ?: findDisableAi(mapProps)
            return when (raw?.trim()?.lowercase()) {
                "true", "1", "yes", "on" -> true
                else -> false
            }
        }
    }

    /** Separate immutable passability; ordinary land blocking remains the existing [blocking]. */
    val waterBlocking: BlockingGrid by lazy {
        val base = dynamicBaseMap
        val mask = playableZoneMask?.takeIf { !it.isFullOpen }
        if (base != null) {
            base.waterBlocking.withExtraBlocked(dynamicAddedCells)
        } else if (staticWaterOverride != null && this.waterObstacles.isEmpty() && mask == null) staticWaterOverride
        else BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { index ->
            val col = index % widthTiles
            val row = index / widthTiles
            (mask != null && !mask.isPlayableIndex(index)) ||
                (col to row) in this.waterObstacles ||
                (staticWaterOverride?.isBlocked(col, row) ?: this.tileSets.waterBlocked(gids.getOrNull(index) ?: 0))
        })
    }

    val hoverBlocking: BlockingGrid by lazy {
        val base = dynamicBaseMap
        val mask = playableZoneMask?.takeIf { !it.isFullOpen }
        if (base != null) {
            base.hoverBlocking.withExtraBlocked(dynamicAddedCells)
        } else if (staticHoverOverride != null && this.waterObstacles.isEmpty() && mask == null) staticHoverOverride
        else BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { index ->
            val col = index % widthTiles
            val row = index / widthTiles
            (mask != null && !mask.isPlayableIndex(index)) ||
                (col to row) in this.waterObstacles ||
                (staticHoverOverride?.isBlocked(col, row)
                    ?: GroundRules.blocked(this.tileSets, gids.getOrNull(index) ?: 0, MovementType.HOVER))
        })
    }

    val overCliffBlocking: BlockingGrid by lazy {
        val base = dynamicBaseMap
        val mask = playableZoneMask?.takeIf { !it.isFullOpen }
        if (base != null) {
            base.overCliffBlocking.withExtraBlocked(dynamicAddedCells)
        } else if (staticOverCliffOverride != null && this.waterObstacles.isEmpty() && mask == null) staticOverCliffOverride
        else BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { index ->
            val col = index % widthTiles
            val row = index / widthTiles
            (mask != null && !mask.isPlayableIndex(index)) ||
                (col to row) in this.waterObstacles ||
                (staticOverCliffOverride?.isBlocked(col, row)
                    ?: GroundRules.blocked(this.tileSets, gids.getOrNull(index) ?: 0, MovementType.OVER_CLIFF))
        })
    }

    val overCliffWaterBlocking: BlockingGrid by lazy {
        val base = dynamicBaseMap
        val mask = playableZoneMask?.takeIf { !it.isFullOpen }
        if (base != null) {
            base.overCliffWaterBlocking.withExtraBlocked(dynamicAddedCells)
        } else if (staticOverCliffWaterOverride != null && this.waterObstacles.isEmpty() && mask == null) staticOverCliffWaterOverride
        else BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { index ->
            val col = index % widthTiles
            val row = index / widthTiles
            (mask != null && !mask.isPlayableIndex(index)) ||
                (col to row) in this.waterObstacles ||
                (staticOverCliffWaterOverride?.isBlocked(col, row)
                    ?: GroundRules.blocked(this.tileSets, gids.getOrNull(index) ?: 0, MovementType.OVER_CLIFF_WATER))
        })
    }

    fun blockingFor(type: MovementType): BlockingGrid = when (type) {
        MovementType.OVER_CLIFF -> overCliffBlocking
        MovementType.OVER_CLIFF_WATER -> overCliffWaterBlocking
        MovementType.WATER -> waterBlocking
        MovementType.HOVER -> hoverBlocking
        else -> blocking
    }

    /**
     * Precomputed per-cell static blocking bitmask across all grounded movement types
     * (`Ground` + `Items` + `PathingOverride` merged) for zero-allocation fog-of-war terrain knowledge
     * projection (`ENG-TEST015-002`).
     *
     * Bidirectional bit-layout contract: MUST stay identical to `TerrainLayerBlockMask`
     * (`Engine/core/.../core/knowledge/PlayerTerrainKnowledge.kt`):
     * bit 0 = LAND, bit 1 = WATER, bit 2 = HOVER, bit 3 = OVER_CLIFF, bit 4 = OVER_CLIFF_WATER,
     * bit 5 = MASK_PRESENT. Kept in `content` without depending on `knowledge` to preserve package DAG.
     */
    val staticLayerBlockMasks: ByteArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val total = widthTiles * heightTiles
        if (total <= 0) return@lazy ByteArray(0)
        val landGrid = blocking
        val waterGrid = waterBlocking
        val hoverGrid = hoverBlocking
        val overCliffGrid = overCliffBlocking
        val overCliffWaterGrid = overCliffWaterBlocking
        ByteArray(total) { index ->
            val col = index % widthTiles
            val row = index / widthTiles
            var mask = 1 shl 5 // LAYER_MASK_PRESENT
            if (landGrid.isBlocked(col, row)) mask = mask or (1 shl 0)
            if (waterGrid.isBlocked(col, row)) mask = mask or (1 shl 1)
            if (hoverGrid.isBlocked(col, row)) mask = mask or (1 shl 2)
            if (overCliffGrid.isBlocked(col, row)) mask = mask or (1 shl 3)
            if (overCliffWaterGrid.isBlocked(col, row)) mask = mask or (1 shl 4)
            mask.toByte()
        }
    }

    /** True when cell `(col, row)` explicitly blocks building placement (`blockBuildings` tile property or outside [playableZoneMask]). */
    fun isBuildingBlocked(col: Int, row: Int): Boolean {
        if (col !in 0 until widthTiles || row !in 0 until heightTiles) return true
        val index = row * widthTiles + col
        val mask = playableZoneMask
        if (mask != null && !mask.isFullOpen && !mask.isPlayableIndex(index)) return true
        return buildingBlockedCells?.get(index)
            ?: GroundRules.buildingBlocked(tileSets, gids.getOrNull(index) ?: 0)
    }

    /** Authoritative ordinary foundation cell; resource-required buildings check their center separately. */
    fun isFoundationBlocked(col: Int, row: Int, type: MovementType): Boolean {
        if (col !in 0 until widthTiles || row !in 0 until heightTiles) return true
        return isBuildingBlocked(col, row) ||
            (if (type == MovementType.AIR) false else blockingFor(type).isBlocked(col, row)) ||
            isResourcePool(col, row)
    }

    /** Current liquid truth for the finite water content; bridge presence alone is not liquid. */
    fun isWater(col: Int, row: Int): Boolean {
        require(col in 0 until widthTiles && row in 0 until heightTiles)
        val index = row * widthTiles + col
        waterCells?.let { return it[index] }
        return GroundRules.liquid(tileSets, gids[index])
    }

    /** Native cK includes water/lava properties and the static cJ passability difference. */
    fun isLiquid(col: Int, row: Int): Boolean {
        if (col !in 0 until widthTiles || row !in 0 until heightTiles) return false
        val index = row * widthTiles + col
        val baseNativeLiquid = nativeLiquidCells?.get(index) ?: GroundRules.nativeLiquid(tileSets, gids[index])
        return baseNativeLiquid || isOverWater(col, row)
    }

    /** Native cJ: static OVER_CLIFF blocked minus WATER blocked; excludes dynamic obstacles. */
    fun isOverWater(col: Int, row: Int): Boolean {
        if (col !in 0 until widthTiles || row !in 0 until heightTiles) return true
        val index = row * widthTiles + col
        val staticOverCliff = staticOverCliffOverride?.isBlocked(col, row)
            ?: GroundRules.blocked(tileSets, gids[index], MovementType.OVER_CLIFF)
        val staticWater = staticWaterOverride?.isBlocked(col, row)
            ?: GroundRules.blocked(tileSets, gids[index], MovementType.WATER)
        return staticOverCliff && !staticWater
    }

    fun isCliff(col: Int, row: Int): Boolean {
        if (col !in 0 until widthTiles || row !in 0 until heightTiles) return true
        val index = row * widthTiles + col
        cliffCells?.let { return it[index] }
        return GroundRules.cliff(tileSets, gids[index])
    }

    fun isResourcePool(col: Int, row: Int): Boolean {
        require(col in 0 until widthTiles && row in 0 until heightTiles)
        resourcePools?.let { return it[row * widthTiles + col] }
        val gid = gids[row * widthTiles + col]
        return GroundRules.resourcePool(tileSets, gid)
    }

    /** Deep value comparison across terrain, visual layers, semantics, objects, and metadata. */
    fun semanticEquals(other: MapDefinition): Boolean {
        if (this === other) return true
        if (widthTiles != other.widthTiles || heightTiles != other.heightTiles ||
            tileWidth != other.tileWidth || tileHeight != other.tileHeight ||
            backgroundColor != other.backgroundColor ||
            isStrategicAiDisabled != other.isStrategicAiDisabled ||
            mapProperties != other.mapProperties ||
            startingUnits != other.startingUnits ||
            mapObjects != other.mapObjects ||
            initialZoneNames != other.initialZoneNames ||
            playableZoneMask != other.playableZoneMask ||
            waterObstacles != other.waterObstacles ||
            triggerInfo.mapType != other.triggerInfo.mapType ||
            triggerInfo.fog != other.triggerInfo.fog ||
            triggerInfo.properties != other.triggerInfo.properties ||
            tileSets.size != other.tileSets.size ||
            visualLayers.size != other.visualLayers.size ||
            !gids.contentEquals(other.gids)
        ) {
            return false
        }
        for (i in tileSets.indices) {
            if (!tileSets[i].semanticEquals(other.tileSets[i])) return false
        }
        for (i in visualLayers.indices) {
            val a = visualLayers[i]
            val b = other.visualLayers[i]
            if (a.name != b.name || a.kind != b.kind || !a.rawGids.contentEquals(b.rawGids)) return false
        }
        if (!staticLayerBlockMasks.contentEquals(other.staticLayerBlockMasks)) return false
        for (row in 0 until heightTiles) {
            for (col in 0 until widthTiles) {
                if (isResourcePool(col, row) != other.isResourcePool(col, row) ||
                    isBuildingBlocked(col, row) != other.isBuildingBlocked(col, row) ||
                    isWater(col, row) != other.isWater(col, row) ||
                    isLiquid(col, row) != other.isLiquid(col, row) ||
                    isCliff(col, row) != other.isCliff(col, row)
                ) {
                    return false
                }
            }
        }
        return true
    }
}

/** GID semantics only: it cannot query a position, world or hidden current ground. */
fun List<TileSetDefinition>.waterBlocked(gid: Int): Boolean = GroundRules.blocked(this, gid, MovementType.WATER)

class TileSetDefinition internal constructor(
    val firstGid: Int,
    val name: String,
    val tileWidth: Int,
    val tileHeight: Int,
    val imagePath: Path,
    blockedTileIds: Set<Int>,
    val tileCount: Int,
    val columns: Int,
    val spacing: Int = 0,
    val margin: Int = 0,
    val transparentColor: String? = null,
    resourcePoolTileIds: Set<Int> = emptySet(),
    waterTileIds: Set<Int> = emptySet(),
    waterBridgeTileIds: Set<Int> = emptySet(),
    hoverBlockedTileIds: Set<Int> = blockedTileIds,
    overCliffBlockedTileIds: Set<Int> = blockedTileIds,
    lavaTileIds: Set<Int> = emptySet(),
    buildingBlockedTileIds: Set<Int> = emptySet(),
    treeTileIds: Set<Int> = emptySet(),
    unitTiles: Map<Int, TileUnitMetadata> = emptyMap(),
    val imageSource: String = imagePath.fileName?.toString() ?: "",
    val tsxSource: String? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    embeddedImageBytes: ByteArray? = null,
) {
    private val ownedEmbeddedImageBytes: ByteArray? = embeddedImageBytes?.copyOf()
    val hasEmbeddedImage: Boolean get() = ownedEmbeddedImageBytes != null
    val embeddedImageSha256: String? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        ownedEmbeddedImageBytes?.let { bytes ->
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = CharArray(digest.size * 2)
            val alphabet = "0123456789abcdef"
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                hex[i * 2] = alphabet[v ushr 4]
                hex[i * 2 + 1] = alphabet[v and 0x0F]
            }
            String(hex)
        }
    }

    fun embeddedImageBytes(): ByteArray? = ownedEmbeddedImageBytes?.copyOf()

    val blockedTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(blockedTileIds))
    val resourcePoolTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(resourcePoolTileIds))
    val waterTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(waterTileIds))
    val waterBridgeTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(waterBridgeTileIds))
    val hoverBlockedTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(hoverBlockedTileIds))
    val overCliffBlockedTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(overCliffBlockedTileIds))
    val lavaTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(lavaTileIds))
    val buildingBlockedTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(buildingBlockedTileIds))
    val treeTileIds: Set<Int> = Collections.unmodifiableSet(LinkedHashSet(treeTileIds))
    val unitTiles: Map<Int, TileUnitMetadata> = Collections.unmodifiableMap(LinkedHashMap(unitTiles))

    fun semanticEquals(other: TileSetDefinition): Boolean {
        if (this === other) return true
        return firstGid == other.firstGid &&
            name == other.name &&
            tileWidth == other.tileWidth &&
            tileHeight == other.tileHeight &&
            imagePath == other.imagePath &&
            tileCount == other.tileCount &&
            columns == other.columns &&
            spacing == other.spacing &&
            margin == other.margin &&
            transparentColor == other.transparentColor &&
            imageSource == other.imageSource &&
            tsxSource == other.tsxSource &&
            imageWidth == other.imageWidth &&
            imageHeight == other.imageHeight &&
            blockedTileIds == other.blockedTileIds &&
            resourcePoolTileIds == other.resourcePoolTileIds &&
            waterTileIds == other.waterTileIds &&
            waterBridgeTileIds == other.waterBridgeTileIds &&
            hoverBlockedTileIds == other.hoverBlockedTileIds &&
            overCliffBlockedTileIds == other.overCliffBlockedTileIds &&
            lavaTileIds == other.lavaTileIds &&
            buildingBlockedTileIds == other.buildingBlockedTileIds &&
            treeTileIds == other.treeTileIds &&
            unitTiles == other.unitTiles &&
            embeddedImageSha256 == other.embeddedImageSha256
    }

    constructor(
        firstGid: Int,
        name: String,
        tileWidth: Int,
        tileHeight: Int,
        imagePath: Path,
        blockedTileIds: Set<Int>,
    ) : this(firstGid, name, tileWidth, tileHeight, imagePath, blockedTileIds,
        Int.MAX_VALUE, 0, 0, 0, null)
}

class BlockingGrid private constructor(
    val widthTiles: Int,
    val heightTiles: Int,
    private val cells: BooleanArray,
    @Suppress("UNUSED_PARAMETER") trustedOwned: Boolean,
) {
    constructor(widthTiles: Int, heightTiles: Int, blocked: BooleanArray) : this(
        widthTiles = widthTiles,
        heightTiles = heightTiles,
        cells = validateAndCopyBlocked(widthTiles, heightTiles, blocked),
        trustedOwned = true,
    )

    companion object {
        private fun validateAndCopyBlocked(widthTiles: Int, heightTiles: Int, blocked: BooleanArray): BooleanArray {
            require(widthTiles > 0 && heightTiles > 0 && widthTiles.toLong() * heightTiles == blocked.size.toLong())
            return blocked.copyOf()
        }
    }

    private val blockedIndex = com.rustedwarfare.reforge.core.navigation.BlockedCellIndex(widthTiles, cells)
    val blockedCount: Int = blockedIndex.count

    @Volatile
    private var lazyChebyshevRings: IntArray? = null

    /**
     * Lazily computes exact per-cell Chebyshev (L-infinity) obstacle clearance rings (`0` if blocked,
     * `k` if all cells within Chebyshev distance `<= k - 1` are passable; `32767` on open maps).
     */
    internal fun chebyshevRings(): IntArray {
        lazyChebyshevRings?.let { return it }
        val w = widthTiles
        val h = heightTiles
        val total = w * h
        val inf = 32_767
        val dist = IntArray(total) { i -> if (cells[i]) 0 else inf }
        if (blockedCount > 0) {
            // Pass 1: top-to-bottom, left-to-right (propagates dr >= 0 and dx > 0 on dr == 0)
            for (r in 0 until h) {
                val base = r * w
                val prev = base - w
                for (c in 0 until w) {
                    val idx = base + c
                    var d = dist[idx]
                    if (d == 0) continue
                    if (c > 0) {
                        val v = dist[idx - 1] + 1
                        if (v < d) d = v
                    }
                    if (r > 0) {
                        val up = dist[prev + c] + 1
                        if (up < d) d = up
                        if (c > 0) {
                            val ul = dist[prev + c - 1] + 1
                            if (ul < d) d = ul
                        }
                        if (c + 1 < w) {
                            val ur = dist[prev + c + 1] + 1
                            if (ur < d) d = ur
                        }
                    }
                    dist[idx] = d
                }
            }
            // Pass 2: bottom-to-top, right-to-left (propagates dr <= 0 and dx < 0 on dr == 0)
            for (r in h - 1 downTo 0) {
                val base = r * w
                val next = base + w
                for (c in w - 1 downTo 0) {
                    val idx = base + c
                    var d = dist[idx]
                    if (d == 0) continue
                    if (c + 1 < w) {
                        val v = dist[idx + 1] + 1
                        if (v < d) d = v
                    }
                    if (r + 1 < h) {
                        val dn = dist[next + c] + 1
                        if (dn < d) d = dn
                        if (c > 0) {
                            val dl = dist[next + c - 1] + 1
                            if (dl < d) d = dl
                        }
                        if (c + 1 < w) {
                            val dr = dist[next + c + 1] + 1
                            if (dr < d) d = dr
                        }
                    }
                    dist[idx] = d
                }
            }
            // Pass 3: 1D left-to-right horizontal relaxation completes (dx > |dy|, dy < 0) quadrant exactly
            for (r in 0 until h) {
                val base = r * w
                for (c in 1 until w) {
                    val idx = base + c
                    val v = dist[idx - 1] + 1
                    if (v < dist[idx]) dist[idx] = v
                }
            }
        }
        lazyChebyshevRings = dist
        return dist
    }

    internal fun anyBlocked(firstColumn: Int, lastColumn: Int, firstRow: Int, lastRow: Int,
                            predicate: (Int, Int) -> Boolean): Boolean =
        blockedIndex.any(firstColumn, lastColumn, firstRow, lastRow, predicate)

    internal fun anyBlockedPrim(firstColumn: Int, lastColumn: Int, firstRow: Int, lastRow: Int,
                                predicate: com.rustedwarfare.reforge.core.navigation.IntCellPredicate): Boolean =
        blockedIndex.anyPrim(firstColumn, lastColumn, firstRow, lastRow, predicate)

    internal fun withExtraBlocked(extraCells: Set<Pair<Int, Int>>): BlockingGrid {
        if (extraCells.isEmpty()) return this
        var anyAdded = false
        for ((c, r) in extraCells) {
            if (c in 0 until widthTiles && r in 0 until heightTiles && !cells[r * widthTiles + c]) {
                anyAdded = true
                break
            }
        }
        if (!anyAdded) return this
        val next = cells.copyOf()
        for ((c, r) in extraCells) {
            if (c in 0 until widthTiles && r in 0 until heightTiles) {
                next[r * widthTiles + c] = true
            }
        }
        return BlockingGrid(widthTiles, heightTiles, next, trustedOwned = true)
    }

    internal fun withNonPlayableBlocked(mask: PlayableZoneMask): BlockingGrid {
        if (mask.isFullOpen) return this
        var anyAdded = false
        for (i in cells.indices) {
            if (!mask.isPlayableIndex(i) && !cells[i]) {
                anyAdded = true
                break
            }
        }
        if (!anyAdded) return this
        val next = BooleanArray(cells.size) { i -> cells[i] || !mask.isPlayableIndex(i) }
        return BlockingGrid(widthTiles, heightTiles, next, trustedOwned = true)
    }

    fun isBlocked(col: Int, row: Int): Boolean {
        if (col !in 0 until widthTiles || row !in 0 until heightTiles) {
            throw IndexOutOfBoundsException("Cell ($col, $row) outside $widthTiles x $heightTiles")
        }
        return cells[row * widthTiles + col]
    }
}