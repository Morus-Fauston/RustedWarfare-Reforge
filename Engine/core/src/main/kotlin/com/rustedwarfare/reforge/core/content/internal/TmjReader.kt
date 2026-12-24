package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.ParseException

/**
 * Tiled JSON (`.tmj`) map parser sharing tile semantics and cell-grid derivation with [TmxReader].
 */
internal object TmjReader {
    private const val MAX_MAP_CELLS: Long = 4_194_304L
    private const val MAX_BASE64_CHARS: Int = 32 * 1024 * 1024
    private val blockingProperties = setOf(
        "cliff", "large-cliff", "small-cliff", "cliff-soft", "lava", "lava-cliff", "block-land",
    )
    private val defaultWaterImageNames = setOf("shallowwater.png", "water.png", "deepwater.png")

    fun read(path: Path, tilesetRoots: List<Path> = emptyList()): MapDefinition {
        val absolute = path.toAbsolutePath().normalize()
        val bytes = try {
            Files.readAllBytes(absolute)
        } catch (failure: IOException) {
            reject(ContentErrorCode.BAD_REFERENCE, absolute, reason = failure.message ?: "Cannot read .tmj file")
        }
        val text = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, absolute, reason = "Expected UTF-8 .tmj encoding")
        }
        val parsed = try {
            JsonValue.readJSON(text)
        } catch (failure: ParseException) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, absolute, reason = "Invalid JSON at ${failure.line}:${failure.column}: ${failure.message}")
        }
        if (!parsed.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, absolute, reason = "Expected JSON object root")
        val root = parsed.asObject()

        val orientation = root.get("orientation")?.takeIf { it.isString }?.asString() ?: "orthogonal"
        if (orientation != "orthogonal") {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, absolute, "map", "orientation", orientation, "Only orthogonal maps are supported")
        }
        root.get("renderorder")?.takeIf { it.isString }?.asString()?.let { order ->
            if (order != "right-down") {
                reject(ContentErrorCode.UNSUPPORTED_FEATURE, absolute, "map", "renderorder", order, "Only right-down renderorder is supported")
            }
        }
        if (root.get("infinite")?.takeIf { it.isBoolean }?.asBoolean() == true) {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, absolute, "map", "infinite", "true", "Infinite maps are unsupported")
        }

        val width = requiredPositiveInt(root.get("width"), absolute, "map", "width")
        val height = requiredPositiveInt(root.get("height"), absolute, "map", "height")
        val tileWidth = requiredPositiveInt(root.get("tilewidth"), absolute, "map", "tilewidth")
        val tileHeight = requiredPositiveInt(root.get("tileheight"), absolute, "map", "tileheight")
        if (tileWidth != 20) reject(ContentErrorCode.UNSUPPORTED_FEATURE, absolute, "map", "tilewidth", tileWidth.toString(), "Only 20 is supported")
        if (tileHeight != 20) reject(ContentErrorCode.UNSUPPORTED_FEATURE, absolute, "map", "tileheight", tileHeight.toString(), "Only 20 is supported")
        val cellCountLong = width.toLong() * height.toLong()
        if (cellCountLong > MAX_MAP_CELLS) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, absolute, "map", "width", reason = "Grid size $cellCountLong exceeds $MAX_MAP_CELLS")
        }
        val cellCount = cellCountLong.toInt()
        val backgroundColor = root.get("backgroundcolor")?.takeIf { it.isString && it.asString().isNotBlank() }?.asString()
        val diagnostics = mutableListOf<String>()
        val mapProperties = parsePropertiesArray(root.get("properties"))

        val normalizedRoots = tilesetRoots.map { it.toAbsolutePath().normalize() }
        val resolveAsset: (Path, String, Boolean) -> Path = { refFile, source, isImage ->
            resolveReferencePath(refFile, source, normalizedRoots, isImage)
        }

        val tileSets = parseTileSets(root.get("tilesets"), absolute, tileWidth, tileHeight, normalizedRoots, resolveAsset, diagnostics)
        val layersVal = root.get("layers")
            ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, absolute, "map", "layers", reason = "Missing layers array")
        if (!layersVal.isArray) reject(ContentErrorCode.MALFORMED_SYNTAX, absolute, "map", "layers", reason = "Expected layers array")

        var groundRaw: IntArray? = null
        var groundDetailsRaw: IntArray? = null
        var groundDetails2Raw: IntArray? = null
        var itemsRaw: IntArray? = null
        var pathingOverrideRaw: IntArray? = null
        var unitsRaw: IntArray? = null
        var triggerMapType: String? = null
        var triggerFog: String? = null
        val triggerProps = linkedMapOf<String, String>()
        var ignoredObjectCount = 0
        val spatialObjects = mutableListOf<MapObjectDefinition>()
        var nextAutoUid = 1

        for (layerVal in layersVal.asArray()) {
            if (!layerVal.isObject) continue
            val layer = layerVal.asObject()
            val layerType = layer.get("type")?.takeIf { it.isString }?.asString() ?: "tilelayer"
            val name = layer.get("name")?.takeIf { it.isString }?.asString() ?: ""
            when (layerType) {
                "tilelayer" -> {
                    val lower = name.trim().lowercase()
                    if (lower == "set" || lower == "set-disabled") continue
                    layer.get("width")?.let { if (requiredPositiveInt(it, absolute, "layer", "width") != width) reject(ContentErrorCode.MALFORMED_SYNTAX, absolute, "layer", "width", reason = "Layer width differs from map") }
                    layer.get("height")?.let { if (requiredPositiveInt(it, absolute, "layer", "height") != height) reject(ContentErrorCode.MALFORMED_SYNTAX, absolute, "layer", "height", reason = "Layer height differs from map") }
                    val gids = decodeTileLayerData(layer, absolute, cellCount)
                    when (lower) {
                        "ground" -> {
                            if (groundRaw != null) reject(ContentErrorCode.UNSUPPORTED_LAYER, absolute, "layer", "name", name, "Multiple Ground layers")
                            groundRaw = gids
                        }
                        "grounddetails" -> {
                            if (groundDetailsRaw != null) reject(ContentErrorCode.UNSUPPORTED_LAYER, absolute, "layer", "name", name, "Multiple GroundDetails layers")
                            groundDetailsRaw = gids
                        }
                        "grounddetails2" -> {
                            if (groundDetails2Raw != null) reject(ContentErrorCode.UNSUPPORTED_LAYER, absolute, "layer", "name", name, "Multiple GroundDetails2 layers")
                            groundDetails2Raw = gids
                        }
                        "items", "objects" -> {
                            if (itemsRaw != null) reject(ContentErrorCode.UNSUPPORTED_LAYER, absolute, "layer", "name", name, "Multiple Items layers")
                            itemsRaw = gids
                        }
                        "pathingoverride" -> {
                            if (pathingOverrideRaw != null) reject(ContentErrorCode.UNSUPPORTED_LAYER, absolute, "layer", "name", name, "Multiple PathingOverride layers")
                            pathingOverrideRaw = gids
                        }
                        "units" -> {
                            if (unitsRaw != null) reject(ContentErrorCode.UNSUPPORTED_LAYER, absolute, "layer", "name", name, "Multiple Units layers")
                            unitsRaw = gids
                        }
                        else -> {
                            if (gids.any { it != 0 }) reject(ContentErrorCode.UNSUPPORTED_LAYER, absolute, "layer", "name", name, "Unsupported non-empty layer")
                        }
                    }
                }
                "objectgroup" -> {
                    val objectsArr = layer.get("objects")?.takeIf { it.isArray }?.asArray() ?: continue
                    val isTriggers = name.trim().equals("triggers", ignoreCase = true)
                    for (objVal in objectsArr) {
                        if (!objVal.isObject) continue
                        val obj = objVal.asObject()
                        val objName = obj.get("name")?.takeIf { it.isString }?.asString()?.trim().orEmpty()
                        val objType = obj.get("type")?.takeIf { it.isString }?.asString()?.trim()
                            ?: obj.get("class")?.takeIf { it.isString }?.asString()?.trim()
                            ?: ""
                        val objProps = parsePropertiesArray(obj.get("properties"))
                        if (isTriggers && (objName.equals("map_info", ignoreCase = true) || objType.equals("map_info", ignoreCase = true))) {
                            triggerMapType = objProps["type"] ?: triggerMapType
                            triggerFog = objProps["fog"] ?: triggerFog
                            triggerProps.putAll(objProps)
                        } else if (isTriggers) {
                            ignoredObjectCount++
                        } else {
                            val parsedObj = tryExtractSpatialObject(obj, nextAutoUid++)
                            if (parsedObj != null) spatialObjects.add(parsedObj) else ignoredObjectCount++
                        }
                    }
                }
            }
        }

        val rawGround = groundRaw ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, absolute, "map", "Ground", reason = "Ground layer is absent")
        validateLayerGids(rawGround, absolute, tileSets)
        validateLayerGids(groundDetailsRaw, absolute, tileSets)
        validateLayerGids(groundDetails2Raw, absolute, tileSets)
        validateLayerGids(itemsRaw, absolute, tileSets)
        validateLayerGids(pathingOverrideRaw, absolute, tileSets)
        validateLayerGids(unitsRaw, absolute, tileSets)

        val startingUnits = mutableListOf<MapStartingUnit>()
        val itemsVisualRaw = itemsRaw?.copyOf()
        for (index in 0 until cellCount) {
            val col = index % width
            val row = index / width
            val worldX = (col + 0.5) * tileWidth
            val worldY = (row + 0.5) * tileHeight
            val gClean = GroundRules.stripFlipFlags(rawGround[index])
            val iClean = itemsRaw?.let { GroundRules.stripFlipFlags(it[index]) } ?: 0
            val uClean = unitsRaw?.let { GroundRules.stripFlipFlags(it[index]) } ?: 0
            if (gClean != 0) {
                GroundRules.unitSpawn(tileSets, gClean)?.let { m ->
                    startingUnits.add(MapStartingUnit(m.unitType, m.team, col, row, worldX, worldY, m.variantType, m.isCustomUnit))
                }
            }
            if (iClean != 0) {
                GroundRules.unitSpawn(tileSets, iClean)?.let { m ->
                    startingUnits.add(MapStartingUnit(m.unitType, m.team, col, row, worldX, worldY, m.variantType, m.isCustomUnit))
                    if (itemsVisualRaw != null) itemsVisualRaw[index] = 0
                }
            }
            if (uClean != 0) {
                GroundRules.unitSpawn(tileSets, uClean)?.let { m ->
                    startingUnits.add(MapStartingUnit(m.unitType, m.team, col, row, worldX, worldY, m.variantType, m.isCustomUnit))
                }
            }
        }

        val semantics = TilesBinCodec.bakeCellSemantics(width, height, tileSets, rawGround, itemsRaw)
        if (pathingOverrideRaw != null) {
            for (index in 0 until cellCount) {
                val pClean = GroundRules.stripFlipFlags(pathingOverrideRaw[index])
                if (pClean == 0) continue
                val prevPool = (semantics[index].toInt() and TilesBinCodec.SEM_RESOURCE_POOL) != 0
                semantics[index] = TilesBinCodec.packSemantics(
                    landBlocked = GroundRules.blocked(tileSets, pClean, MovementType.LAND),
                    waterBlocked = GroundRules.blocked(tileSets, pClean, MovementType.WATER),
                    hoverBlocked = GroundRules.blocked(tileSets, pClean, MovementType.HOVER),
                    overCliffBlocked = GroundRules.blocked(tileSets, pClean, MovementType.OVER_CLIFF),
                    overCliffWaterBlocked = GroundRules.blocked(tileSets, pClean, MovementType.OVER_CLIFF_WATER),
                    resourcePool = prevPool || GroundRules.resourcePool(tileSets, pClean),
                    buildingBlocked = GroundRules.buildingBlocked(tileSets, pClean),
                    waterCell = GroundRules.liquid(tileSets, pClean),
                    nativeLiquidCell = GroundRules.nativeLiquid(tileSets, pClean),
                    cliffCell = GroundRules.cliff(tileSets, pClean),
                )
            }
        }

        val landBlocked = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_LAND_BLOCKED) != 0 }
        val waterBlocked = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_WATER_BLOCKED) != 0 }
        val hoverBlocked = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_HOVER_BLOCKED) != 0 }
        val overCliffBlocked = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_OVER_CLIFF_BLOCKED) != 0 }
        val overCliffWaterBlocked = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_OVER_CLIFF_WATER_BLOCKED) != 0 }
        val resourcePools = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_RESOURCE_POOL) != 0 }
        val buildingBlocked = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_BUILDING_BLOCKED) != 0 }
        val waterCells = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_WATER_CELL) != 0 }
        val nativeLiquidCells = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_NATIVE_LIQUID_CELL) != 0 }
        val cliffCells = BooleanArray(cellCount) { (semantics[it].toInt() and TilesBinCodec.SEM_CLIFF_CELL) != 0 }

        val visualLayers = mutableListOf<MapVisualLayer>()
        visualLayers.add(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, rawGround))
        groundDetailsRaw?.let { visualLayers.add(MapVisualLayer("GroundDetails", MapVisualLayerKind.GROUND_DETAILS, it)) }
        groundDetails2Raw?.let { visualLayers.add(MapVisualLayer("GroundDetails2", MapVisualLayerKind.GROUND_DETAILS_2, it)) }
        itemsVisualRaw?.let { visualLayers.add(MapVisualLayer("Items", MapVisualLayerKind.ITEMS, it)) }

        val cleanGroundGids = IntArray(cellCount) { GroundRules.stripFlipFlags(rawGround[it]) }
        return MapDefinition(
            widthTiles = width,
            heightTiles = height,
            tileWidth = tileWidth,
            tileHeight = tileHeight,
            tileSets = tileSets,
            groundGids = cleanGroundGids,
            blocking = BlockingGrid(width, height, landBlocked),
            waterObstacles = emptySet(),
            visualLayers = visualLayers,
            waterBlockingOverride = BlockingGrid(width, height, waterBlocked),
            hoverBlockingOverride = BlockingGrid(width, height, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(width, height, overCliffBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(width, height, overCliffWaterBlocked),
            resourcePoolsOverride = resourcePools,
            buildingBlockedOverride = buildingBlocked,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = nativeLiquidCells,
            cliffCellsOverride = cliffCells,
            startingUnits = startingUnits,
            triggerInfo = MapTriggerInfo(triggerMapType, triggerFog, triggerProps, ignoredObjectCount),
            ignoredDiagnostics = diagnostics,
            mapProperties = mapProperties,
            backgroundColor = backgroundColor,
            mapObjects = spatialObjects,
        )
    }

    private fun parseTileSets(
        raw: JsonValue?,
        path: Path,
        mapTileW: Int,
        mapTileH: Int,
        normalizedRoots: List<Path>,
        resolveAsset: (Path, String, Boolean) -> Path,
        diagnostics: MutableList<String>,
    ): List<TileSetDefinition> {
        if (raw == null || !raw.isArray || raw.asArray().isEmpty) {
            reject(ContentErrorCode.MISSING_REQUIRED_FIELD, path, "map", "tilesets", reason = "No tilesets defined")
        }
        val tileSets = raw.asArray().map { item ->
            if (!item.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, path, "tileset", reason = "Expected tileset object")
            val obj = item.asObject()
            val firstGid = requiredPositiveInt(obj.get("firstgid"), path, "tileset", "firstgid")
            val sourceRaw = obj.get("source")?.takeIf { it.isString && it.asString().isNotBlank() }?.asString()
            if (sourceRaw != null) {
                val resolved = resolveAsset(path, sourceRaw, false)
                if (sourceRaw.endsWith(".tsj", ignoreCase = true) || sourceRaw.endsWith(".json", ignoreCase = true)) {
                    val tsjSize = try { Files.size(resolved) } catch (e: IOException) {
                        reject(ContentErrorCode.BAD_REFERENCE, path, "tileset", "source", sourceRaw, e.message ?: "Cannot stat .tsj")
                    }
                    if (tsjSize > 16L * 1024 * 1024) {
                        reject(ContentErrorCode.MALFORMED_SYNTAX, resolved, "tileset", reason = "External .tsj exceeds 16 MiB limit")
                    }
                    val tsjBytes = try { Files.readAllBytes(resolved) } catch (e: IOException) {
                        reject(ContentErrorCode.BAD_REFERENCE, resolved, "tileset", reason = e.message ?: "Cannot read .tsj")
                    }
                    val tsjText = try {
                        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(tsjBytes)).toString()
                    } catch (_: CharacterCodingException) {
                        reject(ContentErrorCode.MALFORMED_SYNTAX, resolved, "tileset", reason = "Expected UTF-8 .tsj encoding")
                    }
                    val tsjParsed = try {
                        JsonValue.readJSON(tsjText)
                    } catch (e: ParseException) {
                        reject(ContentErrorCode.MALFORMED_SYNTAX, resolved, "tileset", reason = "Invalid .tsj JSON at ${e.line}:${e.column}: ${e.message}")
                    }
                    if (!tsjParsed.isObject) {
                        reject(ContentErrorCode.MALFORMED_SYNTAX, resolved, "tileset", reason = "Expected JSON object root in .tsj")
                    }
                    parseInlineJsonTileset(tsjParsed.asObject(), resolved, firstGid, mapTileW, mapTileH, sourceRaw, resolveAsset)
                } else {
                    TsxReader.read(
                        path = resolved,
                        firstGid = firstGid,
                        tileWidth = mapTileW,
                        tileHeight = mapTileH,
                        tsxSource = sourceRaw,
                        read = Files::readAllBytes,
                        openImage = { Files.newInputStream(it) },
                        resolveImage = { ref, img -> resolveAsset(ref, img, true) },
                        diagnostics = diagnostics,
                    )
                }
            } else {
                parseInlineJsonTileset(obj, path, firstGid, mapTileW, mapTileH, null, resolveAsset)
            }
        }.sortedBy { it.firstGid }

        tileSets.forEachIndexed { idx, ts ->
            if (idx > 0 && tileSets[idx - 1].firstGid == ts.firstGid) {
                reject(ContentErrorCode.BAD_REFERENCE, path, "tileset", "firstgid", ts.firstGid.toString(), "Duplicate firstgid")
            }
            if (idx > 0 && tileSets[idx - 1].firstGid.toLong() + tileSets[idx - 1].tileCount > ts.firstGid) {
                if (normalizedRoots.isEmpty()) {
                    reject(ContentErrorCode.BAD_REFERENCE, path, "tileset", "firstgid", ts.firstGid.toString(), "Tileset ranges overlap")
                }
            }
        }
        return tileSets
    }

    private fun parseInlineJsonTileset(
        obj: JsonObject,
        path: Path,
        firstGid: Int,
        mapTileW: Int,
        mapTileH: Int,
        tsxSource: String?,
        resolveAsset: (Path, String, Boolean) -> Path,
    ): TileSetDefinition {
        val name = obj.get("name")?.takeIf { it.isString }?.asString() ?: "tileset_$firstGid"
        val tileW = requiredPositiveInt(obj.get("tilewidth"), path, "tileset", "tilewidth")
        val tileH = requiredPositiveInt(obj.get("tileheight"), path, "tileset", "tileheight")
        if (tileW != mapTileW || tileH != mapTileH) {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, path, "tileset", "tilewidth", reason = "Tileset tile size differs from map")
        }
        val imageSource = obj.get("image")?.takeIf { it.isString && it.asString().isNotBlank() }?.asString()
            ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, path, "tileset", "image", reason = "Missing tileset image")
        val imagePath = resolveAsset(path, imageSource, true)
        val (actualW, actualH) = readPngDimensions(imagePath, path, imageSource)
        val spacing = obj.get("spacing")?.takeIf { it.isNumber }?.asInt()?.coerceAtLeast(0) ?: 0
        val margin = obj.get("margin")?.takeIf { it.isNumber }?.asInt()?.coerceAtLeast(0) ?: 0
        val availCols = ((actualW.toLong() - 2L * margin + spacing) / (tileW.toLong() + spacing)).toInt().coerceAtLeast(1)
        val availRows = ((actualH.toLong() - 2L * margin + spacing) / (tileH.toLong() + spacing)).toInt().coerceAtLeast(1)
        val columns = obj.get("columns")?.takeIf { it.isNumber }?.asInt()?.takeIf { it > 0 } ?: availCols
        if (columns > availCols) reject(ContentErrorCode.MALFORMED_SYNTAX, path, "tileset", "columns", reason = "Columns exceed PNG width")
        val capacity = availCols.toLong() * availRows.toLong()
        val tileCount = obj.get("tilecount")?.takeIf { it.isNumber }?.asInt()?.takeIf { it > 0 } ?: (columns * availRows)
        if (tileCount.toLong() > capacity) reject(ContentErrorCode.MALFORMED_SYNTAX, path, "tileset", "tilecount", reason = "Tile count exceeds PNG capacity")

        val blocked = mutableSetOf<Int>()
        val hoverBlocked = mutableSetOf<Int>()
        val overCliffBlocked = mutableSetOf<Int>()
        val resourcePools = mutableSetOf<Int>()
        val water = mutableSetOf<Int>()
        val bridges = mutableSetOf<Int>()
        val lava = mutableSetOf<Int>()
        val buildingBlocked = mutableSetOf<Int>()
        val trees = mutableSetOf<Int>()
        val unitTiles = linkedMapOf<Int, TileUnitMetadata>()
        val declaredIds = mutableSetOf<Int>()

        obj.get("tiles")?.takeIf { it.isArray }?.asArray()?.forEach { tVal ->
            if (!tVal.isObject) return@forEach
            val tileObj = tVal.asObject()
            val id = tileObj.get("id")?.takeIf { it.isNumber }?.asInt() ?: return@forEach
            if (id < 0 || id >= tileCount) reject(ContentErrorCode.BAD_REFERENCE, path, "tile", "id", id.toString(), "Tile id outside atlas")
            val props = parsePropertiesArray(tileObj.get("properties"))
            if (props.isEmpty()) return@forEach
            declaredIds.add(id)
            var unitName: String? = null
            var isCustomUnit = false
            var teamValue: String? = null
            var variantType: String? = null
            for ((k, v) in props) {
                when (k) {
                    "res_pool" -> resourcePools.add(id)
                    "water" -> water.add(id)
                    "water-bridge" -> bridges.add(id)
                    "block-buildings" -> buildingBlocked.add(id)
                    "unit" -> {
                        val t = v.trim()
                        if (t.equals("tree", ignoreCase = true)) trees.add(id)
                        else if (t.isNotEmpty()) { unitName = t; isCustomUnit = false }
                    }
                    "customUnit" -> v.trim().takeIf { it.isNotEmpty() }?.let { unitName = it; isCustomUnit = true }
                    "team" -> teamValue = v.trim().takeIf { it.isNotEmpty() }
                    "type" -> variantType = v.trim().takeIf { it.isNotEmpty() }
                    "trees" -> trees.add(id)
                    in blockingProperties -> {
                        blocked.add(id)
                        if (k == "lava" || k == "lava-cliff") lava.add(id)
                        if (k in setOf("large-cliff", "lava", "lava-cliff", "block-land")) hoverBlocked.add(id)
                        if (k in setOf("lava", "lava-cliff", "block-land")) overCliffBlocked.add(id)
                    }
                }
            }
            val resolvedUnit = unitName
            if (resolvedUnit != null) unitTiles[id] = TileUnitMetadata(resolvedUnit, teamValue, variantType, isCustomUnit)
        }
        val imageFileName = imagePath.fileName?.toString()?.lowercase() ?: imageSource.substringAfterLast('/').lowercase()
        if (imageFileName in defaultWaterImageNames && 0 !in declaredIds && tileCount > 0) water.add(0)

        return TileSetDefinition(
            firstGid = firstGid,
            name = name,
            tileWidth = tileW,
            tileHeight = tileH,
            imagePath = imagePath,
            blockedTileIds = blocked,
            tileCount = tileCount,
            columns = columns,
            spacing = spacing,
            margin = margin,
            transparentColor = obj.get("transparentcolor")?.takeIf { it.isString && it.asString().isNotBlank() }?.asString(),
            resourcePoolTileIds = resourcePools,
            waterTileIds = water,
            waterBridgeTileIds = bridges,
            hoverBlockedTileIds = hoverBlocked,
            overCliffBlockedTileIds = overCliffBlocked,
            lavaTileIds = lava,
            buildingBlockedTileIds = buildingBlocked,
            treeTileIds = trees,
            unitTiles = unitTiles,
            imageSource = imageSource,
            tsxSource = tsxSource,
            imageWidth = actualW,
            imageHeight = actualH,
        )
    }

    private fun decodeTileLayerData(layer: JsonObject, path: Path, cellCount: Int): IntArray {
        val dataVal = layer.get("data")
            ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, path, "layer", "data", reason = "Missing tile layer data")
        if (dataVal.isArray) {
            val arr = dataVal.asArray()
            if (arr.size() != cellCount) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, path, "layer", "data", reason = "Cell count ${arr.size()} != $cellCount")
            }
            return IntArray(cellCount) { idx ->
                val el = arr.get(idx)
                if (!el.isNumber) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, path, "layer", "data", idx.toString(), "Expected integer GID at index $idx")
                }
                val d = el.asDouble()
                val rawLong = d.toLong()
                if (!d.isFinite() || rawLong.toDouble() != d || rawLong < 0L || rawLong > 0xFFFFFFFFL) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, path, "layer", "data", d.toString(), "GID out of u32 integer range at index $idx")
                }
                rawLong.toInt()
            }
        }
        if (!dataVal.isString) reject(ContentErrorCode.UNSUPPORTED_ENCODING, path, "layer", "data", reason = "Expected JSON array or base64 string")
        val encoding = layer.get("encoding")?.takeIf { it.isString }?.asString() ?: "base64"
        if (encoding != "base64") reject(ContentErrorCode.UNSUPPORTED_ENCODING, path, "layer", "encoding", encoding, "Unsupported .tmj encoding")
        val rawStr = dataVal.asString()
        if (rawStr.length > MAX_BASE64_CHARS) reject(ContentErrorCode.MALFORMED_SYNTAX, path, "layer", "data", reason = "Base64 payload too large")
        val text = rawStr.filterNot { it.isWhitespace() }
        val rawBytes = try {
            Base64.getDecoder().decode(text)
        } catch (failure: IllegalArgumentException) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, path, "layer", "data", reason = failure.message ?: "Invalid base64 layer payload")
        }
        val compression = layer.get("compression")?.takeIf { it.isString && it.asString().isNotEmpty() }?.asString()
        val expectedBytes = cellCount.toLong() * 4L
        val decoded = try {
            when (compression) {
                null -> rawBytes
                "gzip" -> readBounded(GZIPInputStream(ByteArrayInputStream(rawBytes)), expectedBytes, path)
                "zlib" -> readBounded(InflaterInputStream(ByteArrayInputStream(rawBytes)), expectedBytes, path)
                else -> reject(ContentErrorCode.UNSUPPORTED_ENCODING, path, "layer", "compression", compression, "Unsupported compression")
            }
        } catch (failure: IOException) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, path, "layer", "data", reason = failure.message ?: "Corrupt compressed layer stream")
        }
        if (decoded.size.toLong() != expectedBytes) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, path, "layer", "data", reason = "Decoded byte length mismatch")
        }
        val buf = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(cellCount) { buf.int }
    }

    private fun readBounded(stream: java.io.InputStream, expectedBytes: Long, path: Path): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0L
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > expectedBytes) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, path, "layer", "data", reason = "Decompressed layer exceeds expected size")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private fun validateLayerGids(layerGids: IntArray?, path: Path, tileSets: List<TileSetDefinition>) {
        if (layerGids == null) return
        for (i in layerGids.indices) {
            val raw = layerGids[i]
            val clean = GroundRules.stripFlipFlags(raw)
            if (clean == 0 && raw != 0) reject(ContentErrorCode.BAD_REFERENCE, path, "data", "gid", reason = "Flip flags on GID 0")
            if (clean != 0 && !GroundRules.owns(tileSets, clean)) reject(ContentErrorCode.BAD_REFERENCE, path, "data", "gid", clean.toString(), "Unowned GID")
        }
    }

    private fun tryExtractSpatialObject(obj: JsonObject, fallbackUid: Int): MapObjectDefinition? {
        val uid = obj.get("id")?.takeIf { it.isNumber }?.asInt()?.takeIf { it > 0 } ?: fallbackUid
        val name = obj.get("name")?.takeIf { it.isString }?.asString()?.trim()?.takeIf { it.isNotEmpty() }
        val x = obj.get("x")?.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() } ?: return null
        val y = obj.get("y")?.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() } ?: return null
        val w = obj.get("width")?.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() } ?: 0.0
        val h = obj.get("height")?.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() } ?: 0.0
        val rot = obj.get("rotation")?.takeIf { it.isNumber }?.asDouble()?.takeIf { it.isFinite() } ?: 0.0
        val shape: MapObjectShape = when {
            obj.get("point")?.takeIf { it.isBoolean }?.asBoolean() == true -> MapObjectShape.Point(x, y, rot)
            obj.get("polygon")?.isArray == true -> {
                val pts = obj.get("polygon").asArray().mapNotNull { p ->
                    if (!p.isObject) null else {
                        val px = p.asObject().get("x")?.takeIf { it.isNumber }?.asDouble() ?: return@mapNotNull null
                        val py = p.asObject().get("y")?.takeIf { it.isNumber }?.asDouble() ?: return@mapNotNull null
                        MapObjectVertex(x + px, y + py)
                    }
                }
                if (pts.size < 3) return null
                MapObjectShape.Polygon(pts)
            }
            obj.get("polyline")?.isArray == true -> {
                val pts = obj.get("polyline").asArray().mapNotNull { p ->
                    if (!p.isObject) null else {
                        val px = p.asObject().get("x")?.takeIf { it.isNumber }?.asDouble() ?: return@mapNotNull null
                        val py = p.asObject().get("y")?.takeIf { it.isNumber }?.asDouble() ?: return@mapNotNull null
                        MapObjectVertex(x + px, y + py)
                    }
                }
                if (pts.size < 2) return null
                MapObjectShape.Polyline(pts)
            }
            obj.get("ellipse")?.takeIf { it.isBoolean }?.asBoolean() == true && w > 0.0 && h > 0.0 -> {
                if (w == h) MapObjectShape.Circle(x + w * 0.5, y + h * 0.5, w * 0.5)
                else MapObjectShape.Ellipse(x + w * 0.5, y + h * 0.5, w * 0.5, h * 0.5)
            }
            w > 0.0 && h > 0.0 -> MapObjectShape.Rect(x, y, w, h)
            else -> MapObjectShape.Point(x, y, rot)
        }
        val rawKind = (obj.get("type")?.takeIf { it.isString }?.asString()
            ?: obj.get("class")?.takeIf { it.isString }?.asString() ?: "").trim().lowercase()
        val kind = when (rawKind) {
            "spawn" -> MapObjectKind.SPAWN
            "waypoint" -> MapObjectKind.WAYPOINT
            "camera" -> MapObjectKind.CAMERA
            "text" -> MapObjectKind.TEXT
            else -> MapObjectKind.REGION
        }
        return MapObjectDefinition(uid = uid, name = name, kind = kind, tags = emptyList(), shape = shape, props = emptyMap())
    }

    private fun parsePropertiesArray(raw: JsonValue?): MutableMap<String, String> {
        val out = linkedMapOf<String, String>()
        if (raw == null || !raw.isArray) return out
        for (item in raw.asArray()) {
            if (!item.isObject) continue
            val prop = item.asObject()
            val key = prop.get("name")?.takeIf { it.isString && it.asString().isNotBlank() }?.asString() ?: continue
            val value = prop.get("value") ?: continue
            out[key] = when {
                value.isString -> value.asString()
                value.isBoolean -> value.asBoolean().toString()
                value.isNumber -> value.toString()
                else -> ""
            }
        }
        return out
    }

    private fun resolveReferencePath(
        referencingFile: Path,
        source: String,
        normalizedRoots: List<Path>,
        isImage: Boolean,
    ): Path {
        val cleaned = source.replace('\\', '/').trim()
        if (cleaned.isEmpty() || cleaned.startsWith("/") || cleaned.contains(':')) {
            reject(ContentErrorCode.BAD_REFERENCE, referencingFile, ref = source, reason = "Absolute or drive-qualified asset reference is forbidden")
        }
        val parent = (referencingFile.parent ?: Paths.get(".")).toAbsolutePath().normalize()
        val realParent = runCatching { parent.toRealPath() }.getOrElse { parent }
        val realRoots = normalizedRoots.mapNotNull { runCatching { it.toRealPath() }.getOrNull() }
        val allowedRoots = listOf(realParent) + realRoots

        fun acceptIfSafe(candidate: Path): Path? {
            if (!Files.exists(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
            if (Files.isSymbolicLink(candidate) || !Files.isRegularFile(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
            val real = runCatching { candidate.toRealPath() }.getOrNull() ?: return null
            return if (allowedRoots.any { real.startsWith(it) }) real else null
        }

        val direct = try {
            parent.resolve(cleaned).normalize()
        } catch (e: InvalidPathException) {
            reject(ContentErrorCode.BAD_REFERENCE, referencingFile, ref = source, reason = e.message ?: "Invalid path")
        }
        if (direct.startsWith(parent) || normalizedRoots.any { direct.startsWith(it) }) {
            acceptIfSafe(direct)?.let { return it }
        } else if (Files.exists(direct, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            reject(ContentErrorCode.BAD_REFERENCE, referencingFile, ref = source, reason = "Asset reference escapes allowed map directory")
        }
        val fileName = cleaned.substringAfterLast('/')
        if (fileName.isEmpty() || fileName == "." || fileName == "..") {
            reject(ContentErrorCode.BAD_REFERENCE, referencingFile, ref = source, reason = "Invalid asset filename")
        }
        for (root in normalizedRoots) {
            val candidates = buildList {
                runCatching { root.resolve(cleaned).normalize() }.getOrNull()?.takeIf { it.startsWith(root) }?.let(::add)
                runCatching { root.resolve(fileName).normalize() }.getOrNull()?.takeIf { it.startsWith(root) }?.let(::add)
                if (isImage) {
                    runCatching { root.resolve("bitmaps").resolve(fileName).normalize() }.getOrNull()?.takeIf { it.startsWith(root) }?.let(::add)
                } else {
                    runCatching { root.resolve("terrain").resolve(fileName).normalize() }.getOrNull()?.takeIf { it.startsWith(root) }?.let(::add)
                    runCatching { root.resolve("ridges").resolve(fileName).normalize() }.getOrNull()?.takeIf { it.startsWith(root) }?.let(::add)
                }
            }
            for (cand in candidates) {
                acceptIfSafe(cand)?.let { return it }
            }
        }
        reject(ContentErrorCode.BAD_REFERENCE, referencingFile, ref = source, reason = "Referenced asset not found or outside allowed root")
    }

    private fun readPngDimensions(image: Path, file: Path, source: String): Pair<Int, Int> {
        try {
            DataInputStream(Files.newInputStream(image)).use { input ->
                if (input.readLong() != 0x89504E470D0A1A0AuL.toLong() || input.readInt() != 13 || input.readInt() != 0x49484452) {
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, file, "image", "source", source, "Expected PNG with IHDR header")
                }
                val w = input.readInt()
                val h = input.readInt()
                if (w <= 0 || h <= 0) reject(ContentErrorCode.MALFORMED_SYNTAX, file, "image", "source", source, "Invalid PNG dimensions")
                return w to h
            }
        } catch (failure: IOException) {
            reject(ContentErrorCode.BAD_REFERENCE, file, "image", "source", source, failure.message ?: "Cannot read PNG dimensions")
        }
    }

    private fun requiredPositiveInt(value: JsonValue?, path: Path, section: String, field: String): Int {
        if (value == null || !value.isNumber) {
            reject(ContentErrorCode.MISSING_REQUIRED_FIELD, path, section, field, reason = "Missing positive integer")
        }
        val d = value.asDouble()
        val i = d.toInt()
        if (!d.isFinite() || i.toDouble() != d || i <= 0) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, path, section, field, d.toString(), "Expected positive integer")
        }
        return i
    }
}
