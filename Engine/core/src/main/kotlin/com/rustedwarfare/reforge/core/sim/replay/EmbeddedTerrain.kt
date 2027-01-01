package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.io.*
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.Stringify

/**
 * Portable replay map embedding (`ENG-P039-006` / `ADR-031 §7`):
 * - Tag `0`: gzipped authoritative single-[MapDefinition] grid (no XML, no local paths, no PNGs).
 * - Tag `1`: stripped lightweight `.map` ZIP archive containing ONLY authoritative gameplay files
 *   (canonical `map.json`, ordered `worlds/<id>/tiles.bin`, `worlds/<id>/objects.json`, and
 *   reserved `scripts` slot), automatically stripping all private `assets` PNGs and `preview.png`.
 */
internal object EmbeddedTerrain {
    private const val TAG_SINGLE_MAP = 0
    private const val TAG_STRIPPED_MAP_PACKAGE = 1
    private const val MAX_CELLS = 1_048_576
    private const val MAX_BYTES = 16 shl 20
    private val FIXED_ZIP_MTIME: FileTime = FileTime.fromMillis(1_767_225_600_000L)
    private val layers = listOf(
        MovementType.LAND, MovementType.WATER, MovementType.HOVER,
        MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER,
    )

    fun isStrippedMapPackage(bytes: ByteArray): Boolean =
        bytes.isNotEmpty() && bytes[0].toInt() == TAG_STRIPPED_MAP_PACKAGE

    fun encode(map: MapDefinition): ByteArray {
        val raw = if (map.playableZoneMask != null) map.withPlayableZoneMask(null) else map
        require(raw.widthTiles.toLong() * raw.heightTiles <= MAX_CELLS)
        val output = ByteArrayOutputStream()
        output.write(TAG_SINGLE_MAP)
        val grids = layers.map(raw::blockingFor)
        DataOutputStream(GZIPOutputStream(output)).use { data ->
            with(CheckpointWriter(data)) {
                int(raw.widthTiles)
                int(raw.heightTiles)
                int(raw.tileWidth)
                int(raw.tileHeight)
                boolean(raw.isStrategicAiDisabled)
                list(raw.tileSets) {
                    int(it.firstGid)
                    string(it.imagePath.fileName.toString())
                    int(it.tileCount)
                    int(it.columns)
                    int(it.spacing)
                    int(it.margin)
                }
                list(raw.startingUnits) {
                    string(it.unitType)
                    string(it.team.orEmpty())
                    int(it.col)
                    int(it.row)
                    double(it.worldX)
                    double(it.worldY)
                    string(it.variantType.orEmpty())
                    boolean(it.isCustomUnit)
                }
                list(raw.initialZoneNames) { string(it) }
                list(raw.mapObjects) { obj ->
                    int(obj.uid)
                    boolean(obj.name != null)
                    obj.name?.let { string(it) }
                    int(obj.kind.ordinal)
                    list(obj.tags) { string(it) }
                    writeMapObjectShapeRaw(obj.shape)
                    map(obj.props.toSortedMap()) { k, v ->
                        string(k)
                        writeEmbeddedProp(v)
                    }
                }
                val ground = raw.groundGids
                for (y in 0 until raw.heightTiles) for (x in 0 until raw.widthTiles) {
                    int(ground[y * raw.widthTiles + x])
                    var mask = 0
                    for (k in grids.indices) if (grids[k].isBlocked(x, y)) mask = mask or (1 shl k)
                    if (raw.isResourcePool(x, y)) mask = mask or 32
                    if (raw.isBuildingBlocked(x, y)) mask = mask or 64
                    if (raw.isWater(x, y)) mask = mask or 128
                    if (raw.isLiquid(x, y)) mask = mask or 256
                    if (raw.isCliff(x, y)) mask = mask or 512
                    data.writeShort(mask)
                }
            }
        }
        return output.toByteArray()
    }

    /**
     * Builds a stripped lightweight `.map` ZIP payload containing ONLY canonical `map.json`,
     * ordered `worlds/<id>/tiles.bin`, and `worlds/<id>/objects.json` — strictly omitting all
     * private `assets` PNGs and `preview.png` visual blobs.
     */
    fun encodeMapPackage(pkg: LoadedMapPackage): ByteArray {
        val worlds = pkg.worlds.map { sw ->
            StrippedWorldInput(
                id = sw.id,
                map = sw.map,
                wakeOnEnter = sw.wakeOnEnter,
                initiallySelectable = sw.initiallySelectable,
                rulesOverride = sw.rulesOverride,
                backgroundColor = sw.backgroundColor,
            )
        }
        return encodeStrippedPackageZip(
            packageId = pkg.id,
            title = pkg.title,
            dependencies = pkg.dependencies,
            defaultWorldId = pkg.defaultWorldId,
            rulesOverride = pkg.rulesOverride,
            worlds = worlds,
            entryScript = pkg.entryScript,
            scripts = pkg.scripts,
        )
    }

    fun encodeScenarioPackage(scenario: Scenario): ByteArray {
        val effective = scenario.effectiveSubWorlds()
        val worlds = effective.map { sw ->
            val rules = LinkedHashMap<String, String>()
            sw.displayName?.takeIf { it.isNotBlank() }?.let { rules["title"] = it }
            StrippedWorldInput(
                id = sw.worldId,
                map = sw.map,
                wakeOnEnter = sw.wakeOnEnter,
                initiallySelectable = sw.initiallySelectable,
                rulesOverride = rules,
                backgroundColor = sw.map.backgroundColor,
            )
        }
        return encodeStrippedPackageZip(
            packageId = "replay:${scenario.scenarioId.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_.-]+"), "_")}",
            title = scenario.scenarioId,
            dependencies = listOf(CoreModCatalog.CORE_PACK_ID),
            defaultWorldId = scenario.defaultWorldId,
            rulesOverride = emptyMap(),
            worlds = worlds,
            entryScript = scenario.scriptEntry,
            scripts = scenario.scriptSources,
        )
    }

    fun decode(bytes: ByteArray): MapDefinition = checkedReplay {
        require(bytes.isNotEmpty()) { "Empty embedded terrain payload" }
        when (bytes[0].toInt()) {
            TAG_SINGLE_MAP -> decodeSingleMap(bytes.copyOfRange(1, bytes.size))
            TAG_STRIPPED_MAP_PACKAGE -> decodeMapPackage(bytes).defaultSubWorld.map
            else -> throw IllegalArgumentException("Unsupported embedded terrain tag: ${bytes[0].toInt()}")
        }
    }

    fun decodeMapPackage(bytes: ByteArray): LoadedMapPackage = checkedReplay {
        require(bytes.isNotEmpty() && bytes[0].toInt() == TAG_STRIPPED_MAP_PACKAGE) {
            "Embedded payload is not a stripped .map package"
        }
        val zipBytes = bytes.copyOfRange(1, bytes.size)
        require(zipBytes.size in 22..MAX_BYTES) { "Invalid stripped .map payload length" }
        val tmp = Files.createTempFile("rwre-embedded-map-", ".map")
        try {
            Files.write(tmp, zipBytes)
            when (val loaded = ContentLoader.loadMapPackage(tmp)) {
                is ContentResult.Success -> loaded.value
                is ContentResult.Failure -> throw IllegalArgumentException("Invalid embedded .map: ${loaded.error.describe()}")
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    internal fun rawStrippedZipBytes(bytes: ByteArray): ByteArray? =
        if (isStrippedMapPackage(bytes)) bytes.copyOfRange(1, bytes.size) else null

    private data class StrippedWorldInput(
        val id: String,
        val map: MapDefinition,
        val wakeOnEnter: Boolean,
        val initiallySelectable: Boolean = true,
        val rulesOverride: Map<String, String>,
        val backgroundColor: String?,
    )

    private fun encodeStrippedPackageZip(
        packageId: String,
        title: String,
        dependencies: List<String>,
        defaultWorldId: String,
        rulesOverride: Map<String, String>,
        worlds: List<StrippedWorldInput>,
        entryScript: String? = null,
        scripts: Map<String, String> = emptyMap(),
    ): ByteArray {
        val files = sortedMapOf<String, ByteArray>()
        val allTileSets = linkedMapOf<Int, TileSetDefinition>()
        for (w in worlds) {
            for (ts in w.map.tileSets) {
                allTileSets.putIfAbsent(ts.firstGid, ts)
            }
        }
        val tilesetsJson = JsonArray()
        val sortedTileSets = allTileSets.values.sortedBy { it.firstGid }
        for ((idx, ts) in sortedTileSets.withIndex()) {
            val nextFirstGid = sortedTileSets.getOrNull(idx + 1)?.firstGid
            val effectiveCount = when {
                ts.tileCount != Int.MAX_VALUE && ts.tileCount > 0 -> ts.tileCount
                nextFirstGid != null && nextFirstGid > ts.firstGid -> nextFirstGid - ts.firstGid
                else -> 64
            }
            val effectiveCols = ts.columns.takeIf { it > 0 } ?: effectiveCount.coerceAtMost(16).coerceAtLeast(1)
            val rawName = ts.imagePath.fileName?.toString()
                ?: ts.imageSource.replace('\\', '/').substringAfterLast('/').ifBlank { "terrain.png" }
            val safeFile = rawName.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_.-]"), "_").let {
                if (it.endsWith(".png")) it else "$it.png"
            }
            // Rewrite ALL tileset image refs to reforge:base/* so zero assets/*.png bytes enter the replay!
            tilesetsJson.add(
                JsonObject()
                    .add("firstGid", ts.firstGid)
                    .add("name", ts.name.ifBlank { safeFile.removeSuffix(".png") })
                    .add("image", "${CoreModCatalog.BASE_RESOURCE_PACK_ID}/$safeFile")
                    .add("tileWidth", ts.tileWidth)
                    .add("tileHeight", ts.tileHeight)
                    .add("margin", ts.margin)
                    .add("spacing", ts.spacing)
                    .add("columns", effectiveCols)
                    .add("tileCount", effectiveCount),
            )
        }

        val worldsJson = JsonArray()
        for (w in worlds) {
            val raw = if (w.map.playableZoneMask != null) w.map.withPlayableZoneMask(null) else w.map
            val width = raw.widthTiles
            val height = raw.heightTiles
            val semantics = ShortArray(width * height) { idx ->
                val col = idx % width
                val row = idx / width
                val isNativeLiquid = raw.isLiquid(col, row) && !raw.isOverWater(col, row)
                TilesBinCodec.packSemantics(
                    landBlocked = raw.blocking.isBlocked(col, row),
                    waterBlocked = raw.waterBlocking.isBlocked(col, row),
                    hoverBlocked = raw.hoverBlocking.isBlocked(col, row),
                    overCliffBlocked = raw.overCliffBlocking.isBlocked(col, row),
                    overCliffWaterBlocked = raw.overCliffWaterBlocking.isBlocked(col, row),
                    resourcePool = raw.isResourcePool(col, row),
                    buildingBlocked = raw.isBuildingBlocked(col, row),
                    waterCell = raw.isWater(col, row),
                    nativeLiquidCell = isNativeLiquid || raw.isWater(col, row),
                    cliffCell = raw.isCliff(col, row),
                )
            }
            val tilesRel = "worlds/${w.id}/tiles.bin"
            val objectsRel = "worlds/${w.id}/objects.json"
            files[tilesRel] = TilesBinCodec.encode(width, height, raw.visualLayers, semantics)
            files[objectsRel] = buildStrippedObjectsJson(raw).toByteArray(Charsets.UTF_8)

            val wObj = JsonObject()
                .add("id", w.id)
                .add("width", width)
                .add("height", height)
                .add("tileSize", raw.tileWidth)
                .add("tilesFile", tilesRel)
                .add("objectsFile", objectsRel)
                .add("wakeOnEnter", w.wakeOnEnter)
                .add("initiallySelectable", w.initiallySelectable)
            if (raw.initialZoneNames.isNotEmpty()) {
                val zonesArr = JsonArray()
                for (z in raw.initialZoneNames) zonesArr.add(z)
                wObj.add("initialZones", zonesArr)
            }
            val mergedWorldRules = LinkedHashMap<String, String>(raw.mapProperties)
            mergedWorldRules.putAll(w.rulesOverride)
            if (mergedWorldRules.isNotEmpty()) {
                val rObj = JsonObject()
                for ((k, v) in mergedWorldRules.toSortedMap()) rObj.add(k, v)
                wObj.add("rulesOverride", rObj)
            }
            w.backgroundColor?.let { wObj.add("backgroundColor", it) }
            worldsJson.add(wObj)
        }

        val manifest = JsonObject()
            .add("formatVersion", 1)
            .add("id", packageId)
            .add("title", title)
            .add("dependencies", JsonArray().apply { dependencies.forEach { add(it) } })
            .add("defaultWorld", defaultWorldId)
            .add("tilesets", tilesetsJson)
            .add("worlds", worldsJson)
        if (rulesOverride.isNotEmpty()) {
            val rObj = JsonObject()
            for ((k, v) in rulesOverride.toSortedMap()) rObj.add(k, v)
            manifest.add("rulesOverride", rObj)
        }
        entryScript?.replace('\\', '/')?.trim()?.takeIf { it.isNotEmpty() }?.let {
            manifest.add("entryScript", it)
        }
        for ((rel, src) in scripts.toSortedMap()) {
            val norm = rel.replace('\\', '/').trim()
            if (norm.isNotEmpty()) {
                require(norm.startsWith("scripts/") && !norm.contains("..") && !norm.contains("//")) {
                    "Invalid script archive path '$rel'"
                }
                files[norm] = src.toByteArray(Charsets.UTF_8)
            }
        }
        files["map.json"] = manifest.toString(Stringify.PLAIN).toByteArray(Charsets.UTF_8)

        val out = ByteArrayOutputStream()
        out.write(TAG_STRIPPED_MAP_PACKAGE)
        ZipOutputStream(out).use { zos ->
            for ((rel, data) in files) {
                val entry = ZipEntry(rel).apply {
                    lastModifiedTime = FIXED_ZIP_MTIME
                    creationTime = FIXED_ZIP_MTIME
                    lastAccessTime = FIXED_ZIP_MTIME
                }
                zos.putNextEntry(entry)
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun buildStrippedObjectsJson(raw: MapDefinition): String {
        val arr = JsonArray()
        var nextUid = (raw.mapObjects.maxOfOrNull { it.uid } ?: 0) + 1
        val existingSpawnKeys = HashSet<String>()
        for (obj in raw.mapObjects) {
            val o = JsonObject().add("uid", obj.uid).add("kind", obj.kind.wireName)
            obj.name?.let { o.add("name", it) }
            if (obj.tags.isNotEmpty()) {
                val tArr = JsonArray()
                for (t in obj.tags) tArr.add(t)
                o.add("tags", tArr)
            }
            o.add("shape", serializeShapeJson(obj.shape))
            if (obj.props.isNotEmpty()) {
                val pObj = JsonObject()
                for ((k, v) in obj.props.toSortedMap()) {
                    addPropToJson(pObj, k, v)
                }
                o.add("props", pObj)
            }
            if (obj.kind == MapObjectKind.SPAWN || obj.kind == MapObjectKind.UNIT && !obj.preplaced) {
                val c = obj.shape.center()
                val unitProp = (obj.props["unitType"] as? MapObjectPropValue.StringValue)?.value?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "commandCenter"
                existingSpawnKeys.add("${c.x.toRawBits()}:${c.y.toRawBits()}:$unitProp")
            }
            arr.add(o)
        }
        for (su in raw.startingUnits) {
            val key = "${su.worldX.toRawBits()}:${su.worldY.toRawBits()}:${su.unitType}"
            if (key in existingSpawnKeys) continue
            val props = JsonObject().add("unitType", su.unitType)
            su.team?.let { props.add("team", it) }
            su.variantType?.let { props.add("variantType", it) }
            if (su.isCustomUnit) props.add("isCustomUnit", true)
            arr.add(
                JsonObject()
                    .add("uid", nextUid++)
                    .add("kind", MapObjectKind.SPAWN.wireName)
                    .add("shape", JsonObject().add("type", "point").add("x", su.worldX).add("y", su.worldY))
                    .add("props", props),
            )
        }
        return JsonObject().add("formatVersion", 1).add("objects", arr).toString(Stringify.PLAIN)
    }

    private fun serializeShapeJson(shape: MapObjectShape): JsonObject = when (shape) {
        is MapObjectShape.Point -> JsonObject().add("type", "point").add("x", shape.x).add("y", shape.y).apply {
            if (shape.rotation != 0.0) add("rotation", shape.rotation)
        }
        is MapObjectShape.Rect -> JsonObject().add("type", "rect").add("x", shape.x).add("y", shape.y)
            .add("width", shape.width).add("height", shape.height)
        is MapObjectShape.Circle -> JsonObject().add("type", "circle").add("x", shape.x).add("y", shape.y)
            .add("radius", shape.radius)
        is MapObjectShape.Ellipse -> JsonObject().add("type", "ellipse").add("x", shape.x).add("y", shape.y)
            .add("radiusX", shape.radiusX).add("radiusY", shape.radiusY)
        is MapObjectShape.Polygon -> JsonObject().add("type", "polygon").add(
            "points",
            JsonArray().apply { shape.points.forEach { add(JsonArray().add(it.x).add(it.y)) } },
        )
        is MapObjectShape.Polyline -> JsonObject().add("type", "polyline").add(
            "points",
            JsonArray().apply { shape.points.forEach { add(JsonArray().add(it.x).add(it.y)) } },
        )
    }

    private fun decodeSingleMap(gzipBytes: ByteArray): MapDefinition {
        val output = ByteArrayOutputStream()
        GZIPInputStream(gzipBytes.inputStream()).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_BYTES)
                output.write(buffer, 0, count)
            }
        }
        val data = DataInputStream(output.toByteArray().inputStream())
        with(CheckpointReader(data)) {
            val w = int().also { require(it in 1..4096) }
            val h = int().also { require(it in 1..4096) }
            require(w * h <= MAX_CELLS)
            val tw = int().also { require(it in 1..1024) }
            val th = int().also { require(it in 1..1024) }
            val disabled = boolean()
            val sets = List(int().also { require(it in 0..1024) }) {
                val first = int().also { require(it > 0) }
                val image = string().also { require(it.matches(Regex("[^/:\\\\]+[.](?i:png|jpg|webp)"))) }
                val count = int().also { require(it in 1..MAX_CELLS || it == Int.MAX_VALUE) }
                val columns = int().also { require(it in 0..65536) }
                val spacing = int().also { require(it in 0..1024) }
                val margin = int().also { require(it in 0..1024) }
                TileSetDefinition(first, image, tw, th, Paths.get(image), emptySet(), count, columns, spacing, margin)
            }
            val spawns = List(int().also { require(it in 0..65536) }) {
                MapStartingUnit(
                    string(), string().ifEmpty { null }, int(), int(), double(), double(),
                    string().ifEmpty { null }, boolean(),
                )
            }
            val initialZones = list { string() }
            val mapObjects = list {
                val uid = int()
                val name = if (boolean()) string() else null
                val kind = ordinal(MapObjectKind.entries)
                val tags = list { string() }
                val shape = readMapObjectShapeRaw()
                val props = map { string() to readEmbeddedProp() }
                MapObjectDefinition(uid, name, kind, tags, shape, props)
            }
            val ground = IntArray(w * h)
            val masks = Array(10) { BooleanArray(w * h) }
            for (i in ground.indices) {
                ground[i] = int()
                val mask = data.readUnsignedShort()
                for (bit in masks.indices) masks[bit][i] = mask and (1 shl bit) != 0
            }
            require(data.read() == -1)
            fun grid(index: Int) = BlockingGrid(w, h, masks[index])
            return MapDefinition(
                w, h, tw, th, sets, ground, grid(0),
                visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, ground)),
                waterBlockingOverride = grid(1), hoverBlockingOverride = grid(2), overCliffBlockingOverride = grid(3),
                overCliffWaterBlockingOverride = grid(4), resourcePoolsOverride = masks[5], buildingBlockedOverride = masks[6],
                waterCellsOverride = masks[7], nativeLiquidCellsOverride = masks[8], cliffCellsOverride = masks[9],
                startingUnits = spawns, mapProperties = mapOf("disableAi" to disabled.toString()),
                mapObjects = mapObjects, initialZoneNames = initialZones,
            )
        }
    }

    private fun propToJsonValue(value: MapObjectPropValue): org.hjson.JsonValue = when (value) {
        MapObjectPropValue.NullValue -> org.hjson.JsonValue.NULL
        is MapObjectPropValue.BooleanValue -> org.hjson.JsonValue.valueOf(value.value)
        is MapObjectPropValue.NumberValue -> org.hjson.JsonValue.valueOf(value.value)
        is MapObjectPropValue.StringValue -> org.hjson.JsonValue.valueOf(value.value)
        is MapObjectPropValue.ArrayValue -> JsonArray().apply { value.values.forEach { add(propToJsonValue(it)) } }
        is MapObjectPropValue.ObjectValue -> JsonObject().apply {
            for ((k, v) in value.fields.toSortedMap()) addPropToJson(this, k, v)
        }
    }

    private fun addPropToJson(target: JsonObject, key: String, value: MapObjectPropValue) {
        target.add(key, propToJsonValue(value))
    }

    private fun CheckpointWriter.writeEmbeddedProp(value: MapObjectPropValue) {
        when (value) {
            MapObjectPropValue.NullValue -> int(0)
            is MapObjectPropValue.BooleanValue -> { int(1); boolean(value.value) }
            is MapObjectPropValue.NumberValue -> { int(2); double(value.value) }
            is MapObjectPropValue.StringValue -> { int(3); string(value.value) }
            is MapObjectPropValue.ArrayValue -> { int(4); list(value.values) { writeEmbeddedProp(it) } }
            is MapObjectPropValue.ObjectValue -> {
                int(5)
                map(value.fields.toSortedMap()) { k, v -> string(k); writeEmbeddedProp(v) }
            }
        }
    }

    private fun CheckpointReader.readEmbeddedProp(): MapObjectPropValue = when (int()) {
        0 -> MapObjectPropValue.NullValue
        1 -> MapObjectPropValue.BooleanValue(boolean())
        2 -> MapObjectPropValue.NumberValue(double())
        3 -> MapObjectPropValue.StringValue(string())
        4 -> MapObjectPropValue.ArrayValue(list { readEmbeddedProp() })
        5 -> MapObjectPropValue.ObjectValue(map { string() to readEmbeddedProp() })
        else -> throw IllegalArgumentException("Invalid embedded prop tag")
    }
}
