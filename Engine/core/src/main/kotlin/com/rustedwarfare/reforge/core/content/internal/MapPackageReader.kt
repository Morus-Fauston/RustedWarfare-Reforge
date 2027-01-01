package com.rustedwarfare.reforge.core.content.internal

import com.rustedwarfare.reforge.core.content.*
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.ParseException

/**
 * Dual-mode isomorphic `.map` package loader (ADR-031 Decision 1).
 *
 * Loads identical [LoadedMapPackage] instances from both `<name>.map/` development directories
 * and `<name>.map` managed ZIP archives with zero temporary-file leakage.
 */
internal object MapPackageReader {
    private const val MAX_PREVIEW_BYTES: Long = 4L * 1024 * 1024
    private const val MAX_PREVIEW_EDGE: Int = 1024
    private const val MAX_PRIVATE_PNG_BYTES: Long = 16L * 1024 * 1024
    private const val BUILTIN_TILESET_PREFIX: String = "${CoreModCatalog.BASE_RESOURCE_PACK_ID}/"

    private val allowedManifestKeys = setOf(
        "formatVersion", "id", "title", "dependencies", "defaultWorld",
        "entryScript", "tilesets", "worlds", "rulesOverride", "preview", "category", "briefing", "seats",
    )
    private val allowedWorldKeys = setOf(
        "id", "width", "height", "tileSize", "tilesFile", "objectsFile",
        "initialZones", "wakeOnEnter", "initiallySelectable", "rulesOverride", "backgroundColor",
    )
    private val allowedTilesetKeys = setOf(
        "firstGid", "name", "image", "tileWidth", "tileHeight",
        "margin", "spacing", "columns", "tileCount", "transparentColor", "tiles",
    )
    private val allowedTilePropKeys = setOf(
        "blocked", "blockLand", "hoverBlocked", "overCliffBlocked", "cliff", "lava",
        "water", "waterBridge", "resourcePool", "blockBuildings", "tree", "unit",
    )
    private val allowedUnitMetaKeys = setOf("unitType", "team", "variantType", "isCustomUnit")

    fun isMapPackagePath(path: Path): Boolean {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) return true
        val fileName = path.fileName?.toString() ?: return false
        return fileName.equals("map.json", ignoreCase = true) || fileName.endsWith(".map", ignoreCase = true)
    }

    fun read(path: Path): LoadedMapPackage {
        val normalized = path.toAbsolutePath().normalize()
        if (!Files.exists(normalized, NOFOLLOW_LINKS)) {
            reject(ContentErrorCode.BAD_REFERENCE, normalized, reason = "Map package path does not exist")
        }
        if (Files.isSymbolicLink(normalized)) {
            reject(ContentErrorCode.BAD_REFERENCE, normalized, reason = "Symbolic link map package root is forbidden")
        }
        if (Files.isDirectory(normalized, NOFOLLOW_LINKS)) {
            val realRoot = normalized.toRealPath()
            val manifest = realRoot.resolve("map.json")
            if (Files.isSymbolicLink(manifest) || !Files.isRegularFile(manifest, NOFOLLOW_LINKS)) {
                reject(ContentErrorCode.MISSING_REQUIRED_FIELD, manifest, "map.json", reason = "Missing regular map.json in .map directory")
            }
            return readFromDirectoryRoot(realRoot, manifest)
        }
        if (!Files.isRegularFile(normalized, NOFOLLOW_LINKS)) {
            reject(ContentErrorCode.BAD_REFERENCE, normalized, reason = "Expected regular file or directory")
        }
        if (normalized.fileName?.toString()?.equals("map.json", ignoreCase = true) == true) {
            val parent = normalized.parent
                ?: reject(ContentErrorCode.BAD_REFERENCE, normalized, reason = "map.json has no parent directory")
            if (Files.isSymbolicLink(parent)) {
                reject(ContentErrorCode.BAD_REFERENCE, parent, reason = "Symbolic link map package root is forbidden")
            }
            return readFromDirectoryRoot(parent.toRealPath(), normalized.toRealPath())
        }

        // ZIP archive mode: extract to private temp staging dir and always delete in finally (zero temp leakage).
        val stage = Files.createTempDirectory("reforge-map-pkg-").toRealPath()
        try {
            val manifest = try {
                ManagedArchive.extract(
                    archive = normalized,
                    stage = stage,
                    maxEntries = ManagedArchive.MAP_PACKAGE_MAX_ENTRIES,
                    maxBytes = ManagedArchive.MAP_PACKAGE_MAX_BYTES,
                    manifestNames = ManagedArchive.MAP_MANIFEST_NAMES,
                )
            } catch (failure: RuntimeException) {
                reject(
                    ContentErrorCode.MALFORMED_SYNTAX,
                    normalized,
                    "archive",
                    reason = failure.message ?: "Invalid or unsafe .map ZIP archive",
                )
            } catch (failure: IOException) {
                reject(
                    ContentErrorCode.MALFORMED_SYNTAX,
                    normalized,
                    "archive",
                    reason = failure.message ?: "Cannot read .map ZIP archive",
                )
            }
            return readFromDirectoryRoot(manifest.parent.toRealPath(), manifest)
        } finally {
            deleteTree(stage)
        }
    }

    // Generated packages never resolve filenames on disk, even when a generated entry is missing.
    internal fun readGenerated(source: Path, files: Map<String, ByteArray>): LoadedMapPackage =
        readFromDirectoryRoot(source, source.resolve("map.json"), files)

    private fun readFromDirectoryRoot(
        root: Path, manifestPath: Path, generated: Map<String, ByteArray>? = null,
    ): LoadedMapPackage {
        val manifestBytes = generated?.getValue("map.json") ?: readContainedFile(root, "map.json", manifestPath)
        val manifestText = decodeUtf8(manifestBytes, manifestPath, "map.json")
        val parsed = try {
            JsonValue.readJSON(manifestText)
        } catch (failure: ParseException) {
            reject(
                ContentErrorCode.MALFORMED_SYNTAX,
                manifestPath,
                "map.json",
                reason = "Invalid JSON at ${failure.line}:${failure.column}: ${failure.message}",
            )
        }
        if (!parsed.isObject) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, "map.json", reason = "Expected top-level JSON object")
        }
        val fields = strictObject(parsed.asObject(), allowedManifestKeys, manifestPath, "map.json")
        val formatVersion = requiredPositiveInt(fields["formatVersion"], manifestPath, "map.json", "formatVersion")
        if (formatVersion != 1) {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifestPath, "map.json", "formatVersion", formatVersion.toString(), "Only formatVersion 1 is supported")
        }
        val id = requiredNonBlankString(fields["id"], manifestPath, "map.json", "id")
        val title = requiredNonBlankString(fields["title"], manifestPath, "map.json", "title")
        val metadata = readLobby(fields, manifestPath)
        val dependencies = parseStringList(fields["dependencies"], manifestPath, "map.json", "dependencies")
        val defaultWorld = requiredNonBlankString(fields["defaultWorld"], manifestPath, "map.json", "defaultWorld")
        val entryScript = fields["entryScript"]?.takeIf { !it.isNull }?.let { raw ->
            val rel = normalizeSafeSubPath(requiredNonBlankString(raw, manifestPath, "map.json", "entryScript"), manifestPath, "map.json", "entryScript")
            if (generated == null) resolveContainedRegularFile(root, rel, manifestPath, "map.json", "entryScript")
            rel
        }
        val mapRulesOverride = parseRulesOverride(fields["rulesOverride"], manifestPath, "map.json")
        val previewAsset = if (generated != null) null else readOptionalPreview(root, fields["preview"], manifestPath)
        val scriptSources = generated?.filterKeys { it.startsWith("scripts/") }?.mapValues { it.value.toString(Charsets.UTF_8) }
            ?: MapPackageScriptScanner.collectScripts(root, manifestPath)

        val privateAssets = LinkedHashMap<String, MapPackageBinaryAsset>()
        readSoundAssets(root, generated, privateAssets)
        val (tilesetSpecs, tilesetDefinitions) = parseTilesets(root, fields["tilesets"], manifestPath, privateAssets, generated)

        val worldsVal = fields["worlds"]
            ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, manifestPath, "map.json", "worlds", reason = "Missing worlds array")
        if (!worldsVal.isArray || worldsVal.asArray().isEmpty) {
            reject(ContentErrorCode.MISSING_REQUIRED_FIELD, manifestPath, "map.json", "worlds", reason = "worlds must be a non-empty array")
        }

        val seenWorldIds = HashSet<String>()
        val loadedWorlds = ArrayList<LoadedMapSubWorld>(worldsVal.asArray().size())
        for ((wIdx, item) in worldsVal.asArray().withIndex()) {
            val section = "worlds[$wIdx]"
            if (!item.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, section, reason = "Expected world object")
            val wFields = strictObject(item.asObject(), allowedWorldKeys, manifestPath, section)
            val worldId = requiredNonBlankString(wFields["id"], manifestPath, section, "id")
            if (!seenWorldIds.add(worldId)) {
                reject(ContentErrorCode.IDENTITY_CONFLICT, manifestPath, section, "id", worldId, "Duplicate worldId in map.json")
            }
            val width = requiredPositiveInt(wFields["width"], manifestPath, section, "width")
            val height = requiredPositiveInt(wFields["height"], manifestPath, section, "height")
            if (width > TilesBinCodec.MAX_DIMENSION_TILES || height > TilesBinCodec.MAX_DIMENSION_TILES ||
                width.toLong() * height.toLong() > TilesBinCodec.MAX_MAP_CELLS
            ) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, section, "width", "${width}x$height",
                    "Sub-world exceeds max dimensions (${TilesBinCodec.MAX_DIMENSION_TILES}) or cell limit (${TilesBinCodec.MAX_MAP_CELLS})")
            }
            val tileSize = wFields["tileSize"]?.takeIf { !it.isNull }
                ?.let { requiredPositiveInt(it, manifestPath, section, "tileSize") } ?: 20
            val tilesFile = normalizeSafeSubPath(
                requiredNonBlankString(wFields["tilesFile"], manifestPath, section, "tilesFile"),
                manifestPath, section, "tilesFile",
            )
            val objectsFile = wFields["objectsFile"]?.takeIf { !it.isNull }?.let {
                normalizeSafeSubPath(requiredNonBlankString(it, manifestPath, section, "objectsFile"), manifestPath, section, "objectsFile")
            }
            val initialZones = parseStringList(wFields["initialZones"], manifestPath, section, "initialZones")
            val wakeOnEnter = parseOptionalBoolean(wFields["wakeOnEnter"], default = false, source = manifestPath, section = section, field = "wakeOnEnter")
            val worldRulesOverride = parseRulesOverride(wFields["rulesOverride"], manifestPath, section)
            val backgroundColor = wFields["backgroundColor"]?.takeIf { !it.isNull }
                ?.let { requiredNonBlankString(it, manifestPath, section, "backgroundColor") }

            val tilesPath = if (generated != null) root.resolve(tilesFile) else resolveContainedRegularFile(root, tilesFile, manifestPath, section, "tilesFile")
            val tilesBytes = generated?.getValue(tilesFile) ?: readContainedFile(root, tilesFile, tilesPath)
            val decodedTiles = TilesBinCodec.decode(tilesBytes, tilesPath, width, height, tilesetDefinitions)

            val objects = if (objectsFile != null) {
                val objPath = if (generated != null) root.resolve(objectsFile) else resolveContainedRegularFile(root, objectsFile, manifestPath, section, "objectsFile")
                val objBytes = generated?.getValue(objectsFile) ?: readContainedFile(root, objectsFile, objPath)
                MapObjectReader.read(objBytes, objPath)
            } else {
                emptyList()
            }

            // Validate initialZones references against parsed objects.json (rect or polygon).
            if (initialZones.isNotEmpty()) {
                val namedObjects = objects.mapNotNull { o -> o.name?.let { it to o } }.toMap()
                for (zoneName in initialZones) {
                    val zoneObj = namedObjects[zoneName]
                        ?: reject(ContentErrorCode.BAD_REFERENCE, manifestPath, section, "initialZones", zoneName, "Unknown initialZones object")
                    if (zoneObj.shape !is MapObjectShape.Rect && zoneObj.shape !is MapObjectShape.Polygon) {
                        reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifestPath, section, "initialZones", zoneName,
                            "initialZones entry must reference a rect or polygon MapObject")
                    }
                }
            }

            val mergedProps = LinkedHashMap<String, String>(mapRulesOverride)
            mergedProps.putAll(worldRulesOverride)
            val mapDefinition = buildSubWorldMapDefinition(
                width = width,
                height = height,
                tileSize = tileSize,
                tileSets = tilesetDefinitions,
                decodedTiles = decodedTiles,
                objects = objects,
                initialZones = initialZones,
                mapProperties = mergedProps,
                backgroundColor = backgroundColor,
                scriptSources = if (worldId == defaultWorld) scriptSources else emptyMap(),
            )

            loadedWorlds.add(
                LoadedMapSubWorld(
                    id = worldId,
                    widthTiles = width,
                    heightTiles = height,
                    tileSize = tileSize,
                    tilesFile = tilesFile,
                    objectsFile = objectsFile,
                    initialZones = initialZones,
                    wakeOnEnter = wakeOnEnter,
                    initiallySelectable = parseOptionalBoolean(wFields["initiallySelectable"], default = true,
                        source = manifestPath, section = section, field = "initiallySelectable"),
                    rulesOverride = worldRulesOverride,
                    backgroundColor = backgroundColor,
                    objects = objects,
                    map = mapDefinition,
                ),
            )
        }

        if (loadedWorlds.none { it.initiallySelectable }) {
            reject(ContentErrorCode.BAD_REFERENCE, manifestPath, "map.json", "worlds", defaultWorld,
                "At least one world must be selectable")
        }
        if (defaultWorld !in seenWorldIds) {
            reject(ContentErrorCode.BAD_REFERENCE, manifestPath, "map.json", "defaultWorld", defaultWorld,
                "defaultWorld does not match any declared world id")
        }

        val compiledScript = if (entryScript != null) {
            val catalog = com.rustedwarfare.reforge.core.sim.script.ScriptWorldCatalog(
                defaultWorldId = defaultWorld,
                objectsByWorldId = loadedWorlds.associateTo(LinkedHashMap()) { it.id to it.objects },
            )
            when (val res = com.rustedwarfare.reforge.core.sim.script.RwcmdCompiler.compile(entryScript, scriptSources, catalog)) {
                is com.rustedwarfare.reforge.core.sim.script.ScriptCompileResult.Ok -> res.program
                is com.rustedwarfare.reforge.core.sim.script.ScriptCompileResult.Err -> {
                    val first = res.errors.first()
                    val code = when (first.code) {
                        "unknown-map-object", "unknown-sub-world", "unknown-script-module" -> ContentErrorCode.BAD_REFERENCE
                        else -> ContentErrorCode.MALFORMED_SYNTAX
                    }
                    reject(code, manifestPath, first.pos.file, "${first.pos.line}:${first.pos.column}", first.code, first.message)
                }
            }
        } else null

        // loadMap projects the package to its default world for path selection and TMX imports.
        loadedWorlds.first { it.id == defaultWorld }.map.apply {
            scriptHazards = compiledScript?.hazards.orEmpty()
            this.lobby = metadata
        }
        return LoadedMapPackage(
            formatVersion = formatVersion,
            id = id,
            title = title,
            dependencies = dependencies,
            defaultWorldId = defaultWorld,
            entryScript = entryScript,
            tilesets = tilesetSpecs,
            worlds = loadedWorlds,
            rulesOverride = mapRulesOverride,
            previewImage = previewAsset,
            privateAssets = privateAssets,
            scripts = scriptSources,
            compiledScript = compiledScript,
        )
    }

    private fun readLobby(fields: Map<String, JsonValue>, path: Path): MapLobby {
        fun bad(key: String, reason: String): Nothing =
            reject(ContentErrorCode.MALFORMED_SYNTAX, path, "map.json", key, reason = reason)
        val category = fields["category"]?.let { requiredNonBlankString(it, path, "map.json", "category") } ?: "skirmish"
        if (category != "skirmish" && category != "campaign_demo") bad("category", "Unknown category")
        val briefing = fields["briefing"]?.let { requiredNonBlankString(it, path, "map.json", "briefing") }.orEmpty()
        if (briefing.length > 256) bad("briefing", "Briefing too long")
        val seats = fields["seats"] ?: return MapLobby(category, briefing)
        if (!seats.isObject) bad("seats", "Expected seat configuration")
        val options = strictObject(seats.asObject(), setOf("teams", "locked"), path, "seats")
        val raw = options["teams"]
        if (raw == null || !raw.isArray || raw.asArray().size() !in 2..10) bad("teams", "Expected 2 to 10 ordered teams")
        val teams = raw.asArray().map { requiredPositiveInt(it, path, "seats", "teams") }
        if (teams.any { it > 10 }) bad("teams", "Invalid team number")
        val locked = parseOptionalBoolean(options["locked"], false, path, "seats", "locked")
        return MapLobby(category, briefing, java.util.Collections.unmodifiableList(teams), locked)
    }

    private fun buildSubWorldMapDefinition(
        width: Int,
        height: Int,
        tileSize: Int,
        tileSets: List<TileSetDefinition>,
        decodedTiles: TilesBinCodec.DecodedTilesBin,
        objects: List<MapObjectDefinition>,
        initialZones: List<String>,
        mapProperties: Map<String, String>,
        backgroundColor: String?,
        scriptSources: Map<String, String> = emptyMap(),
    ): MapDefinition {
        val cellCount = width * height
        val groundLayer = decodedTiles.visualLayers.first { it.kind == MapVisualLayerKind.GROUND }
        val groundRaw = groundLayer.rawGids
        val cleanGroundGids = IntArray(cellCount) { GroundRules.stripFlipFlags(groundRaw[it]) }

        val landBlocked = BooleanArray(cellCount)
        val waterBlocked = BooleanArray(cellCount)
        val hoverBlocked = BooleanArray(cellCount)
        val overCliffBlocked = BooleanArray(cellCount)
        val overCliffWaterBlocked = BooleanArray(cellCount)
        val resourcePools = BooleanArray(cellCount)
        val buildingBlocked = BooleanArray(cellCount)
        val waterCells = BooleanArray(cellCount)
        val nativeLiquidCells = BooleanArray(cellCount)
        val cliffCells = BooleanArray(cellCount)

        for (i in 0 until cellCount) {
            val sem = decodedTiles.semanticAt(i)
            landBlocked[i] = (sem and TilesBinCodec.SEM_LAND_BLOCKED) != 0
            waterBlocked[i] = (sem and TilesBinCodec.SEM_WATER_BLOCKED) != 0
            hoverBlocked[i] = (sem and TilesBinCodec.SEM_HOVER_BLOCKED) != 0
            overCliffBlocked[i] = (sem and TilesBinCodec.SEM_OVER_CLIFF_BLOCKED) != 0
            overCliffWaterBlocked[i] = (sem and TilesBinCodec.SEM_OVER_CLIFF_WATER_BLOCKED) != 0
            resourcePools[i] = (sem and TilesBinCodec.SEM_RESOURCE_POOL) != 0
            buildingBlocked[i] = (sem and TilesBinCodec.SEM_BUILDING_BLOCKED) != 0
            waterCells[i] = (sem and TilesBinCodec.SEM_WATER_CELL) != 0
            nativeLiquidCells[i] = (sem and TilesBinCodec.SEM_NATIVE_LIQUID_CELL) != 0
            cliffCells[i] = (sem and TilesBinCodec.SEM_CLIFF_CELL) != 0
        }

        val spawnObjects = objects.filterNot { it.preplaced }.map {
            if (it.kind != MapObjectKind.UNIT) it
            else MapObjectDefinition(it.uid, it.name, MapObjectKind.SPAWN, it.tags, it.shape, it.props)
        }
        val spawnUnits = MapObjectReader.extractStartingUnits(spawnObjects, width, height, tileSize, tileSize)
        return MapDefinition(
            widthTiles = width,
            heightTiles = height,
            tileWidth = tileSize,
            tileHeight = tileSize,
            tileSets = tileSets,
            groundGids = cleanGroundGids,
            blocking = BlockingGrid(width, height, landBlocked),
            waterObstacles = emptySet(),
            visualLayers = decodedTiles.visualLayers,
            waterBlockingOverride = BlockingGrid(width, height, waterBlocked),
            hoverBlockingOverride = BlockingGrid(width, height, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(width, height, overCliffBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(width, height, overCliffWaterBlocked),
            resourcePoolsOverride = resourcePools,
            buildingBlockedOverride = buildingBlocked,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = nativeLiquidCells,
            cliffCellsOverride = cliffCells,
            startingUnits = spawnUnits,
            triggerInfo = MapTriggerInfo(
                mapType = mapProperties["mapType"],
                fog = mapProperties["fog"],
                properties = mapProperties,
            ),
            mapProperties = mapProperties,
            backgroundColor = backgroundColor,
            mapObjects = objects,
            initialZoneNames = initialZones,
            scriptSources = scriptSources,
        )
    }

    private fun parseTilesets(
        root: Path,
        raw: JsonValue?,
        manifestPath: Path,
        privateAssets: MutableMap<String, MapPackageBinaryAsset>,
        generated: Map<String, ByteArray>?,
    ): Pair<List<MapPackageTilesetSpec>, List<TileSetDefinition>> {
        if (raw == null || raw.isNull) return emptyList<MapPackageTilesetSpec>() to emptyList()
        if (!raw.isArray) reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, "map.json", "tilesets", reason = "Expected tilesets array")
        val specs = ArrayList<MapPackageTilesetSpec>()
        val defs = ArrayList<TileSetDefinition>()
        for ((idx, item) in raw.asArray().withIndex()) {
            val section = "tilesets[$idx]"
            if (!item.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, section, reason = "Expected tileset object")
            val ts = strictObject(item.asObject(), allowedTilesetKeys, manifestPath, section)
            val firstGid = requiredPositiveInt(ts["firstGid"], manifestPath, section, "firstGid")
            val name = requiredNonBlankString(ts["name"], manifestPath, section, "name")
            val rawImage = requiredNonBlankString(ts["image"], manifestPath, section, "image")
            val tileWidth = ts["tileWidth"]?.takeIf { !it.isNull }
                ?.let { requiredPositiveInt(it, manifestPath, section, "tileWidth") } ?: 20
            val tileHeight = ts["tileHeight"]?.takeIf { !it.isNull }
                ?.let { requiredPositiveInt(it, manifestPath, section, "tileHeight") } ?: 20
            val margin = ts["margin"]?.takeIf { !it.isNull }
                ?.let { requiredNonNegativeInt(it, manifestPath, section, "margin") } ?: 0
            val spacing = ts["spacing"]?.takeIf { !it.isNull }
                ?.let { requiredNonNegativeInt(it, manifestPath, section, "spacing") } ?: 0
            val declaredColumns = ts["columns"]?.takeIf { !it.isNull }
                ?.let { requiredPositiveInt(it, manifestPath, section, "columns") }
            val declaredTileCount = ts["tileCount"]?.takeIf { !it.isNull }
                ?.let { requiredPositiveInt(it, manifestPath, section, "tileCount") }
            val transparentColor = ts["transparentColor"]?.takeIf { !it.isNull }
                ?.let { requiredNonBlankString(it, manifestPath, section, "transparentColor") }

            val normalizedImageSource: String
            val imagePath: Path
            val actualImgW: Int
            val actualImgH: Int
            val embeddedBytes: ByteArray?
            val columns: Int
            val tileCount: Int

            if (rawImage.startsWith(BUILTIN_TILESET_PREFIX)) {
                val builtInRel = normalizeSafeSubPath(rawImage.removePrefix(BUILTIN_TILESET_PREFIX), manifestPath, section, "image")
                normalizedImageSource = builtInRel
                imagePath = Paths.get(builtInRel)
                embeddedBytes = null
                columns = declaredColumns
                    ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, manifestPath, section, "columns", reason = "Built-in tileset requires explicit columns")
                tileCount = declaredTileCount
                    ?: reject(ContentErrorCode.MISSING_REQUIRED_FIELD, manifestPath, section, "tileCount", reason = "Built-in tileset requires explicit tileCount")
                val imgWLong = 2L * margin + columns.toLong() * tileWidth + (columns - 1).coerceAtLeast(0).toLong() * spacing
                val rowsLong = (tileCount.toLong() + columns.toLong() - 1L) / columns.toLong()
                val imgHLong = 2L * margin + rowsLong * tileHeight + (rowsLong - 1L).coerceAtLeast(0L) * spacing
                actualImgW = imgWLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                actualImgH = imgHLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } else {
                val rel = normalizeSafeSubPath(rawImage, manifestPath, section, "image")
                if (!rel.endsWith(".png", ignoreCase = true)) {
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifestPath, section, "image", rel, "Private tileset image must be a .png file")
                }
                val file = if (generated != null) root.resolve(rel) else resolveContainedRegularFile(root, rel, manifestPath, section, "image")
                val pngBytes = generated?.getValue(rel) ?: readContainedFile(root, rel, file, maxBytes = MAX_PRIVATE_PNG_BYTES)
                val (w, h) = readPngDimensions(pngBytes, manifestPath, section, rel)
                val availCols = computeGridExtent(w, tileWidth, margin, spacing, manifestPath, section, "width", rel)
                val availRows = computeGridExtent(h, tileHeight, margin, spacing, manifestPath, section, "height", rel)
                val capacity = availCols.toLong() * availRows.toLong()
                if (capacity > Int.MAX_VALUE) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, section, "tileCount", reason = "Tileset capacity overflow")
                }
                columns = declaredColumns ?: availCols
                if (columns > availCols) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, section, "columns", columns.toString(),
                        "Declared columns exceed actual PNG column capacity $availCols")
                }
                val declaredCapacity = columns.toLong() * availRows.toLong()
                tileCount = declaredTileCount ?: declaredCapacity.coerceAtMost(capacity).toInt()
                if (tileCount.toLong() > declaredCapacity) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, section, "tileCount", tileCount.toString(),
                        "Declared tileCount exceeds PNG capacity for $columns columns x $availRows rows ($declaredCapacity)")
                }
                normalizedImageSource = rel
                imagePath = Paths.get(rel)
                actualImgW = w
                actualImgH = h
                embeddedBytes = pngBytes
                privateAssets.putIfAbsent(rel, MapPackageBinaryAsset(pngBytes))
            }

            val tileSemantics = parseTilesetTileProps(ts["tiles"], tileCount, manifestPath, section)
            specs.add(
                MapPackageTilesetSpec(
                    firstGid = firstGid,
                    name = name,
                    image = rawImage,
                    tileWidth = tileWidth,
                    tileHeight = tileHeight,
                    margin = margin,
                    spacing = spacing,
                    columns = columns,
                    tileCount = tileCount,
                    transparentColor = transparentColor,
                ),
            )
            defs.add(
                TileSetDefinition(
                    firstGid = firstGid,
                    name = name,
                    tileWidth = tileWidth,
                    tileHeight = tileHeight,
                    imagePath = imagePath,
                    blockedTileIds = tileSemantics.blocked,
                    tileCount = tileCount,
                    columns = columns,
                    spacing = spacing,
                    margin = margin,
                    transparentColor = transparentColor,
                    resourcePoolTileIds = tileSemantics.resourcePools,
                    waterTileIds = tileSemantics.water,
                    waterBridgeTileIds = tileSemantics.bridges,
                    hoverBlockedTileIds = tileSemantics.hoverBlocked,
                    overCliffBlockedTileIds = tileSemantics.overCliffBlocked,
                    lavaTileIds = tileSemantics.lava,
                    buildingBlockedTileIds = tileSemantics.buildingBlocked,
                    treeTileIds = tileSemantics.trees,
                    unitTiles = tileSemantics.unitTiles,
                    imageSource = normalizedImageSource,
                    tsxSource = null,
                    imageWidth = actualImgW,
                    imageHeight = actualImgH,
                    embeddedImageBytes = embeddedBytes,
                ),
            )
        }

        val sortedPairs = specs.zip(defs).sortedBy { it.first.firstGid }
        for (i in sortedPairs.indices) {
            val cur = sortedPairs[i].first
            if (cur.firstGid.toLong() + cur.tileCount.toLong() > Int.MAX_VALUE.toLong() + 1L) {
                reject(ContentErrorCode.BAD_REFERENCE, manifestPath, "tilesets", "firstGid", cur.firstGid.toString(), "Tileset GID range overflow")
            }
            if (i > 0) {
                val prev = sortedPairs[i - 1].first
                if (prev.firstGid.toLong() + prev.tileCount.toLong() > cur.firstGid.toLong()) {
                    reject(ContentErrorCode.IDENTITY_CONFLICT, manifestPath, "tilesets", "firstGid", cur.firstGid.toString(),
                        "Tileset GID ranges overlap: '${prev.name}' and '${cur.name}'")
                }
            }
        }
        return sortedPairs.map { it.first } to sortedPairs.map { it.second }
    }

    private class ParsedTilesetProps(
        val blocked: Set<Int>,
        val hoverBlocked: Set<Int>,
        val overCliffBlocked: Set<Int>,
        val resourcePools: Set<Int>,
        val water: Set<Int>,
        val bridges: Set<Int>,
        val lava: Set<Int>,
        val buildingBlocked: Set<Int>,
        val trees: Set<Int>,
        val unitTiles: Map<Int, TileUnitMetadata>,
    )

    private fun parseTilesetTileProps(raw: JsonValue?, tileCount: Int, source: Path, section: String): ParsedTilesetProps {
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
        if (raw == null || raw.isNull) {
            return ParsedTilesetProps(blocked, hoverBlocked, overCliffBlocked, resourcePools, water, bridges, lava, buildingBlocked, trees, unitTiles)
        }
        if (!raw.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "tiles", reason = "Expected tile properties object")
        val seenIds = HashSet<Int>()
        for (member in raw.asObject()) {
            val id = member.name.toIntOrNull()
                ?: reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.tiles", member.name, reason = "Expected integer tile id")
            if (id < 0 || id >= tileCount) {
                reject(ContentErrorCode.BAD_REFERENCE, source, "$section.tiles", member.name, id.toString(), "Tile id outside tileset range")
            }
            if (!seenIds.add(id)) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.tiles", member.name, reason = "Duplicate tile id")
            }
            if (!member.value.isObject) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.tiles.$id", reason = "Expected tile flags object")
            }
            val props = strictObject(member.value.asObject(), allowedTilePropKeys, source, "$section.tiles.$id")
            val isBlocked = parseOptionalBoolean(props["blocked"], false, source, "$section.tiles.$id", "blocked") ||
                parseOptionalBoolean(props["blockLand"], false, source, "$section.tiles.$id", "blockLand")
            val isCliff = parseOptionalBoolean(props["cliff"], false, source, "$section.tiles.$id", "cliff")
            val isLava = parseOptionalBoolean(props["lava"], false, source, "$section.tiles.$id", "lava")
            val isWater = parseOptionalBoolean(props["water"], false, source, "$section.tiles.$id", "water")
            val isBridge = parseOptionalBoolean(props["waterBridge"], false, source, "$section.tiles.$id", "waterBridge")
            val isPool = parseOptionalBoolean(props["resourcePool"], false, source, "$section.tiles.$id", "resourcePool")
            val isBuildBlocked = parseOptionalBoolean(props["blockBuildings"], false, source, "$section.tiles.$id", "blockBuildings")
            val isTree = parseOptionalBoolean(props["tree"], false, source, "$section.tiles.$id", "tree")

            val effectiveBlocked = isBlocked || isCliff || isLava
            val effectiveHover = props["hoverBlocked"]?.let { parseOptionalBoolean(it, false, source, "$section.tiles.$id", "hoverBlocked") }
                ?: (isBlocked || isCliff || isLava)
            val effectiveOverCliff = props["overCliffBlocked"]?.let { parseOptionalBoolean(it, false, source, "$section.tiles.$id", "overCliffBlocked") }
                ?: (isBlocked || isLava)

            if (effectiveBlocked) blocked.add(id)
            if (effectiveHover) hoverBlocked.add(id)
            if (effectiveOverCliff) overCliffBlocked.add(id)
            if (isPool) resourcePools.add(id)
            if (isWater) water.add(id)
            if (isBridge) bridges.add(id)
            if (isLava) lava.add(id)
            if (isBuildBlocked) buildingBlocked.add(id)
            if (isTree) trees.add(id)

            props["unit"]?.takeIf { !it.isNull }?.let { uVal ->
                if (!uVal.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.tiles.$id", "unit", reason = "Expected unit metadata object")
                val uFields = strictObject(uVal.asObject(), allowedUnitMetaKeys, source, "$section.tiles.$id.unit")
                unitTiles[id] = TileUnitMetadata(
                    unitType = requiredNonBlankString(uFields["unitType"], source, "$section.tiles.$id.unit", "unitType"),
                    team = uFields["team"]?.takeIf { !it.isNull }?.let { requiredNonBlankString(it, source, "$section.tiles.$id.unit", "team") },
                    variantType = uFields["variantType"]?.takeIf { !it.isNull }?.let { requiredNonBlankString(it, source, "$section.tiles.$id.unit", "variantType") },
                    isCustomUnit = parseOptionalBoolean(uFields["isCustomUnit"], false, source, "$section.tiles.$id.unit", "isCustomUnit"),
                )
            }
        }
        return ParsedTilesetProps(blocked, hoverBlocked, overCliffBlocked, resourcePools, water, bridges, lava, buildingBlocked, trees, unitTiles)
    }

    private fun readSoundAssets(
        root: Path,
        generated: Map<String, ByteArray>?,
        assets: MutableMap<String, MapPackageBinaryAsset>,
    ) {
        val limit = 1024 * 1024
        val prefix = "assets/sounds/"
        val accepted = Regex("assets/sounds/[A-Za-z0-9_-][A-Za-z0-9_.-]*[.]ogg")
        var total = 0L
        fun accept(rel: String) {
            if (".." in rel || !accepted.matches(rel)) {
                reject(ContentErrorCode.BAD_REFERENCE, root, ref = rel, reason = "Expected a flat .ogg sound name")
            }
            val bytes = if (generated != null) generated.getValue(rel) else {
                val file = resolveContainedRegularFile(root, rel, root, "assets", "sounds")
                readContainedFile(root, rel, file, limit.toLong())
            }
            total += bytes.size
            if (bytes.size > limit || total > 8L * limit) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, root, ref = rel, reason = "Map sound size limit exceeded")
            }
            if (bytes.size < 27 || String(bytes, 0, 4, Charsets.US_ASCII) != "OggS" || bytes[4].toInt() != 0 ||
                bytes.size < 27 + (bytes[26].toInt() and 255)) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, root, ref = rel, reason = "Expected an OggS page header")
            }
            assets[rel] = MapPackageBinaryAsset(bytes)
        }
        if (generated != null) {
            generated.keys.filter { it.startsWith(prefix) }.sorted().forEach(::accept)
            return
        }
        val dir = root.resolve("assets").resolve("sounds")
        if (Files.isSymbolicLink(dir.parent) || Files.isSymbolicLink(dir)) {
            reject(ContentErrorCode.BAD_REFERENCE, dir, reason = "Linked map sound directory")
        }
        if (!Files.exists(dir, NOFOLLOW_LINKS)) return
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS) || !dir.toRealPath().startsWith(root)) {
            reject(ContentErrorCode.BAD_REFERENCE, dir, reason = "Invalid map sound directory")
        }
        Files.newDirectoryStream(dir).use { files ->
            for (file in files) accept(prefix + file.fileName)
        }
    }

    private fun readOptionalPreview(root: Path, rawPreview: JsonValue?, manifestPath: Path): MapPackageBinaryAsset? {
        val rel = if (rawPreview != null && !rawPreview.isNull) {
            normalizeSafeSubPath(requiredNonBlankString(rawPreview, manifestPath, "map.json", "preview"), manifestPath, "map.json", "preview")
        } else {
            val defaultPreview = root.resolve("preview.png")
            if (!Files.exists(defaultPreview, NOFOLLOW_LINKS)) return null
            "preview.png"
        }
        if (!rel.endsWith(".png", ignoreCase = true)) {
            reject(ContentErrorCode.UNSUPPORTED_FEATURE, manifestPath, "map.json", "preview", rel, "Preview image must be a .png file")
        }
        val file = resolveContainedRegularFile(root, rel, manifestPath, "map.json", "preview")
        val bytes = readContainedFile(root, rel, file, maxBytes = MAX_PREVIEW_BYTES)
        val (w, h) = readPngDimensions(bytes, manifestPath, "map.json", rel)
        if (w > MAX_PREVIEW_EDGE || h > MAX_PREVIEW_EDGE) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, manifestPath, "map.json", "preview", "${w}x$h",
                "Preview image dimensions exceed ${MAX_PREVIEW_EDGE}x${MAX_PREVIEW_EDGE}")
        }
        return MapPackageBinaryAsset(bytes)
    }

    private fun computeGridExtent(
        pixels: Int,
        tileSize: Int,
        margin: Int,
        spacing: Int,
        source: Path,
        section: String,
        field: String,
        ref: String,
    ): Int {
        val available = pixels.toLong() - 2L * margin + spacing
        val pitch = tileSize.toLong() + spacing
        if (available < pitch) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, ref, "PNG dimensions smaller than one tile")
        }
        return (available / pitch).toInt()
    }

    private fun readPngDimensions(bytes: ByteArray, source: Path, section: String, ref: String): Pair<Int, Int> {
        if (bytes.size < 24) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "image", ref, "PNG too short for IHDR header")
        }
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readLong() != 0x89504E470D0A1A0AuL.toLong() || input.readInt() != 13 || input.readInt() != 0x49484452) {
                    reject(ContentErrorCode.UNSUPPORTED_FEATURE, source, section, "image", ref, "Expected PNG with IHDR header")
                }
                val w = input.readInt()
                val h = input.readInt()
                if (w <= 0 || h <= 0) {
                    reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "image", ref, "Invalid PNG dimensions ${w}x$h")
                }
                w to h
            }
        } catch (failure: IOException) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "image", ref, failure.message ?: "Cannot read PNG IHDR")
        }
    }

    private fun normalizeSafeSubPath(raw: String, source: Path, section: String, field: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains('\\') || trimmed.contains(':')) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, raw, "Sub-path must be a safe relative POSIX path")
        }
        val segments = trimmed.split('/')
        if (segments.size > 24) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, raw, "Sub-path nesting depth exceeds limit")
        }
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == "..") {
                reject(ContentErrorCode.BAD_REFERENCE, source, section, field, raw, "Sub-path traversal segment forbidden")
            }
            try {
                ManagedArchive.checkName(seg)
            } catch (_: IllegalArgumentException) {
                reject(ContentErrorCode.BAD_REFERENCE, source, section, field, raw, "Invalid path segment '$seg'")
            }
        }
        return segments.joinToString("/")
    }

    private fun resolveContainedRegularFile(root: Path, rel: String, source: Path, section: String, field: String): Path {
        var cur = root
        for (segment in rel.split('/')) {
            cur = cur.resolve(segment)
            if (Files.isSymbolicLink(cur)) {
                reject(ContentErrorCode.BAD_REFERENCE, source, section, field, rel, "Symbolic link segment inside map package is forbidden")
            }
        }
        val candidate = cur.normalize()
        if (!candidate.startsWith(root) || candidate == root) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, rel, "Path escapes map package root")
        }
        if (!Files.exists(candidate, NOFOLLOW_LINKS)) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, rel, "Referenced file does not exist")
        }
        if (!Files.isRegularFile(candidate, NOFOLLOW_LINKS)) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, rel, "Referenced path must be an ordinary regular file")
        }
        val real = candidate.toRealPath()
        if (!real.startsWith(root)) {
            reject(ContentErrorCode.BAD_REFERENCE, source, section, field, rel, "Resolved path escapes map package root")
        }
        return real
    }

    private fun readContainedFile(root: Path, rel: String, file: Path, maxBytes: Long = ManagedArchive.MAP_PACKAGE_MAX_BYTES): ByteArray {
        val real = file.toRealPath()
        if (!real.startsWith(root) || !Files.isRegularFile(real, NOFOLLOW_LINKS)) {
            reject(ContentErrorCode.BAD_REFERENCE, file, reason = "File outside package root: $rel")
        }
        val size = Files.size(real)
        if (size > maxBytes) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, file, ref = rel, reason = "File size $size exceeds limit $maxBytes")
        }
        return Files.readAllBytes(real)
    }

    private fun decodeUtf8(bytes: ByteArray, source: Path, section: String): String = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, reason = "Expected valid UTF-8")
    }

    private fun strictObject(obj: JsonObject, allowed: Set<String>, source: Path, section: String): Map<String, JsonValue> {
        val result = LinkedHashMap<String, JsonValue>()
        for (member in obj) {
            if (member.name in result) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, member.name, reason = "Duplicate field")
            }
            if (member.name !in allowed) {
                reject(ContentErrorCode.UNSUPPORTED_FIELD, source, section, member.name, reason = "Unknown field")
            }
            result[member.name] = member.value
        }
        return result
    }

    private fun requiredNonBlankString(value: JsonValue?, source: Path, section: String, field: String): String {
        if (value == null) reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, section, field, reason = "Missing string field")
        if (!value.isString) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, reason = "Expected string")
        val s = value.asString()
        if (s.isBlank() || s.any { it.isISOControl() }) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, s, "Expected non-blank string without control characters")
        }
        return s
    }

    private fun requiredPositiveInt(value: JsonValue?, source: Path, section: String, field: String): Int {
        val i = requiredNonNegativeInt(value, source, section, field)
        if (i <= 0) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, i.toString(), "Expected positive integer")
        return i
    }

    private fun requiredNonNegativeInt(value: JsonValue?, source: Path, section: String, field: String): Int {
        if (value == null) reject(ContentErrorCode.MISSING_REQUIRED_FIELD, source, section, field, reason = "Missing integer field")
        if (!value.isNumber) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, reason = "Expected integer")
        val d = value.asDouble()
        val i = d.toInt()
        if (!d.isFinite() || i.toDouble() != d || i < 0) {
            reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, d.toString(), "Expected non-negative integer")
        }
        return i
    }

    private fun parseOptionalBoolean(value: JsonValue?, default: Boolean, source: Path, section: String, field: String): Boolean {
        if (value == null || value.isNull) return default
        if (!value.isBoolean) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, reason = "Expected boolean")
        return value.asBoolean()
    }

    private fun parseStringList(value: JsonValue?, source: Path, section: String, field: String): List<String> {
        if (value == null || value.isNull) return emptyList()
        if (!value.isArray) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, reason = "Expected string array")
        val result = ArrayList<String>(value.asArray().size())
        for (el in value.asArray()) {
            if (!el.isString) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, reason = "Expected string element")
            val s = el.asString()
            if (s.isBlank() || s.any { it.isISOControl() }) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, field, s, "Invalid blank or control string")
            }
            result.add(s)
        }
        return result
    }

    private fun parseRulesOverride(value: JsonValue?, source: Path, section: String): Map<String, String> {
        if (value == null || value.isNull) return emptyMap()
        if (!value.isObject) reject(ContentErrorCode.MALFORMED_SYNTAX, source, section, "rulesOverride", reason = "Expected object")
        val result = LinkedHashMap<String, String>()
        for (m in value.asObject()) {
            if (m.name in result) {
                reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.rulesOverride", m.name, reason = "Duplicate rule key")
            }
            result[m.name] = when {
                m.value.isString -> m.value.asString()
                m.value.isBoolean -> m.value.asBoolean().toString()
                m.value.isNumber -> {
                    val d = m.value.asDouble()
                    if (!d.isFinite()) reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.rulesOverride", m.name, reason = "Non-finite rule value")
                    val asLong = d.toLong()
                    if (asLong.toDouble() == d) asLong.toString() else d.toString()
                }
                else -> reject(ContentErrorCode.MALFORMED_SYNTAX, source, "$section.rulesOverride", m.name, reason = "Expected scalar rule value")
            }
        }
        return result
    }

    private fun deleteTree(root: Path) {
        if (!Files.exists(root, NOFOLLOW_LINKS)) return
        runCatching {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { entry ->
                    runCatching { Files.deleteIfExists(entry) }
                }
            }
        }
    }
}
