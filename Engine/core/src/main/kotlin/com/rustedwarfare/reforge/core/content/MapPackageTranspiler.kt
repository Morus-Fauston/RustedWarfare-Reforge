package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.TmjReader
import com.rustedwarfare.reforge.core.content.internal.TmxReader
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.Stringify

/** Output packaging form produced by [MapPackageTranspiler]. */
enum class MapPackageOutputFormat {
    DIRECTORY,
    ZIP,
}

/** Deterministic transpilation options for converting `.tmx` or `.tmj` maps into `.map` packages. */
data class MapTranspileOptions(
    val packageId: String? = null,
    val title: String? = null,
    val dependencies: List<String> = listOf(CoreModCatalog.CORE_PACK_ID),
    val worldId: String = "main",
    val tilesetFallbackRoots: List<Path> = emptyList(),
    val previewPngPath: Path? = null,
)

/** Summary returned by [MapPackageTranspiler.transpile]. */
data class MapTranspileResult(
    val outputPath: Path,
    val format: MapPackageOutputFormat,
    val packageId: String,
    val title: String,
    val worldId: String,
    val sha256: String,
)

/**
 * Deterministic `TMX / TMJ -> .map` transpiler and packager (ADR-031 Decision 1).
 *
 * Emits canonical sorted JSON, deterministic sparse `RWTM` `tiles.bin`, and fixed-timestamp
 * sorted ZIP entries so identical inputs always produce byte-identical SHA-256 outputs.
 */
object MapPackageTranspiler {
    private val FIXED_ZIP_MTIME: FileTime = FileTime.fromMillis(1_767_225_600_000L) // 2026-01-01T00:00:00Z
    private val BUILTIN_TILESET_FILES: Set<String> = setOf(
        "base_terrain.png",
        "units_markers.png",
        "grass.png",
        "dirt.png",
        "sand.png",
        "shallow_water.png",
        "deep_water.png",
        "mountain.png",
        "snow.png",
        "lava.png",
        "ridge.png",
        "bridge.png",
        "misc.png",
    )

    fun transpile(
        sourcePath: Path,
        outputPath: Path,
        format: MapPackageOutputFormat,
        options: MapTranspileOptions = MapTranspileOptions(),
    ): MapTranspileResult {
        val normSource = sourcePath.toAbsolutePath().normalize()
        val sourceName = normSource.fileName?.toString() ?: error("Invalid source path: $normSource")
        val lowerName = sourceName.lowercase(Locale.ROOT)
        val loaded = when {
            lowerName.endsWith(".tmx") -> TmxReader.read(normSource, options.tilesetFallbackRoots)
            lowerName.endsWith(".tmj") -> TmjReader.read(normSource, options.tilesetFallbackRoots)
            else -> error("Unsupported map source extension (expected .tmx or .tmj): $sourceName")
        }
        val (packageId, title, worldId, files) = generate(sourceName, loaded, options)
        if (loaded.scriptSources.isNotEmpty()) {
            com.rustedwarfare.reforge.core.content.internal.MapPackageReader.readGenerated(normSource, files)
        }
        // 6. Emit DIRECTORY or deterministic ZIP
        val normOutput = outputPath.toAbsolutePath().normalize()
        val sha256 = when (format) {
            MapPackageOutputFormat.DIRECTORY -> writeDirectory(normOutput, files)
            MapPackageOutputFormat.ZIP -> writeDeterministicZip(normOutput, files)
        }
        return MapTranspileResult(normOutput, format, packageId, title, worldId, sha256)
    }

    internal fun inMemory(source: Path, loaded: MapDefinition, roots: List<Path>): LoadedMapPackage {
        val files = generate(source.fileName.toString(), loaded, MapTranspileOptions(tilesetFallbackRoots = roots)).files
        return com.rustedwarfare.reforge.core.content.internal.MapPackageReader.readGenerated(source, files)
    }

    private data class Generated(
        val id: String, val title: String, val world: String, val files: Map<String, ByteArray>,
    )

    private fun generate(sourceName: String, loaded: MapDefinition, options: MapTranspileOptions): Generated {
        val stem = sourceName.substringBeforeLast('.')
        val slug = stem.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "map" }
        val packageId = options.packageId?.trim()?.takeIf { it.isNotEmpty() } ?: "local:$slug"
        val title = options.title?.trim()?.takeIf { it.isNotEmpty() } ?: stem
        val worldId = options.worldId.trim().ifEmpty { "main" }
        require('.' !in worldId && '/' !in worldId && '\\' !in worldId) {
            "Invalid worldId (must be a single safe identifier without path separators or dots): $worldId"
        }
        ManagedArchive.checkName(worldId)
        require(loaded.tileWidth == loaded.tileHeight) { "Non-square tile dimensions are unsupported by .map tileSize" }

        val files = sortedMapOf<String, ByteArray>()

        // 1. Tilesets: reference reforge:base/* for built-in placeholder sheets, otherwise bundle private PNG under assets/.
        val usedAssetNames = LinkedHashMap<Path, String>()
        val usedRelPaths = HashSet<String>()
        val tilesetsJson = JsonArray()
        val sortedTileSets = loaded.tileSets.sortedBy { it.firstGid }
        for ((tsIdx, ts) in sortedTileSets.withIndex()) {
            val nextFirstGid = sortedTileSets.getOrNull(tsIdx + 1)?.firstGid
            val effectiveTileCount = if (nextFirstGid != null && ts.firstGid.toLong() + ts.tileCount.toLong() > nextFirstGid.toLong()) {
                (nextFirstGid - ts.firstGid).coerceAtLeast(1)
            } else {
                ts.tileCount
            }
            val imgFileName = ts.imagePath.fileName?.toString()
                ?: ts.imageSource.replace('\\', '/').substringAfterLast('/')
            val isBuiltIn = !ts.hasEmbeddedImage && imgFileName.lowercase(Locale.ROOT) in BUILTIN_TILESET_FILES &&
                isUnderAnyFallbackRoot(ts.imagePath, options.tilesetFallbackRoots)
            val imageRef = if (ts.hasEmbeddedImage) {
                val rel = "assets/embedded/${ts.firstGid}.png"
                files[rel] = checkNotNull(ts.embeddedImageBytes())
                rel
            } else if (isBuiltIn) {
                "${CoreModCatalog.BASE_RESOURCE_PACK_ID}/${imgFileName.lowercase(Locale.ROOT)}"
            } else {
                val absImg = ts.imagePath.toAbsolutePath().normalize()
                usedAssetNames.getOrPut(absImg) {
                    val base = sanitizeAssetFileName(imgFileName)
                    var rel = "assets/$base"
                    var suffix = 2
                    while (!usedRelPaths.add(rel.lowercase(Locale.ROOT))) {
                        val stemPart = base.removeSuffix(".png")
                        rel = "assets/${stemPart}_${suffix++}.png"
                    }
                    require(!Files.isSymbolicLink(absImg) && Files.isRegularFile(absImg, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        "Tileset image must be an ordinary non-symlink file: $absImg"
                    }
                    require(Files.size(absImg) <= 16L * 1024 * 1024) { "Private map image exceeds 16 MiB" }
                    files[rel] = Files.readAllBytes(absImg)
                    rel
                }
            }
            tilesetsJson.add(buildTilesetJson(ts, imageRef, effectiveTileCount))
        }

        // 2. Pre-baked cell semantics extracted directly from loaded MapDefinition (preserves PathingOverride & Items).
        val w = loaded.widthTiles
        val h = loaded.heightTiles
        val cellCount = w * h
        val semantics = ShortArray(cellCount) { idx ->
            val col = idx % w
            val row = idx / w
            val isNativeLiquid = loaded.isLiquid(col, row) && !loaded.isOverWater(col, row)
            TilesBinCodec.packSemantics(
                landBlocked = loaded.blocking.isBlocked(col, row),
                waterBlocked = loaded.waterBlocking.isBlocked(col, row),
                hoverBlocked = loaded.hoverBlocking.isBlocked(col, row),
                overCliffBlocked = loaded.overCliffBlocking.isBlocked(col, row),
                overCliffWaterBlocked = loaded.overCliffWaterBlocking.isBlocked(col, row),
                resourcePool = loaded.isResourcePool(col, row),
                buildingBlocked = loaded.isBuildingBlocked(col, row),
                waterCell = loaded.isWater(col, row),
                nativeLiquidCell = isNativeLiquid || loaded.isWater(col, row),
                cliffCell = loaded.isCliff(col, row),
            )
        }
        val tilesRel = "worlds/$worldId/tiles.bin"
        files[tilesRel] = TilesBinCodec.encode(w, h, loaded.visualLayers, semantics)

        // 3. Pure spatial objects.json (starting units mapped to kind="spawn" + any spatial objects).
        val objectsRel = "worlds/$worldId/objects.json"
        files[objectsRel] = buildObjectsJson(loaded).toByteArray(Charsets.UTF_8)

        for ((path, source) in loaded.scriptSources) files[path] = source.toByteArray(Charsets.UTF_8)

        // 4. Optional preview.png (validate non-symlink, <= 4 MiB, PNG IHDR 1..1024x1024)
        val previewRel = options.previewPngPath?.let { p ->
            val absPreview = p.toAbsolutePath().normalize()
            require(!Files.isSymbolicLink(absPreview) && Files.isRegularFile(absPreview, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                "Preview image must be an ordinary non-symlink file: $absPreview"
            }
            val size = Files.size(absPreview)
            require(size in 24L..4_194_304L) { "Preview image exceeds 4 MiB limit: $size" }
            val bytes = Files.readAllBytes(absPreview)
            val dims = PngImages.inspect(bytes, allowRgb = true)
            require(dims.width in 1..1024 && dims.height in 1..1024) {
                "Preview image dimensions ${dims.width}x${dims.height} exceed 1024x1024"
            }
            files["preview.png"] = bytes
            "preview.png"
        }

        // 5. Canonical map.json
        val manifestJson = buildManifestJson(
            packageId = packageId,
            title = title,
            dependencies = options.dependencies,
            worldId = worldId,
            loaded = loaded,
            tilesRel = tilesRel,
            objectsRel = objectsRel,
            tilesetsJson = tilesetsJson,
            previewRel = previewRel,
        )
        files["map.json"] = manifestJson.toByteArray(Charsets.UTF_8)

        assertSafeRelativeKeys(files)
        return Generated(packageId, title, worldId, files)
    }

    private fun isUnderAnyFallbackRoot(imagePath: Path, roots: List<Path>): Boolean {
        val normImg = imagePath.toAbsolutePath().normalize()
        return roots.any { normImg.startsWith(it.toAbsolutePath().normalize()) }
    }

    private fun sanitizeAssetFileName(raw: String): String {
        val stem = raw.substringBeforeLast('.').lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_.-]+"), "_")
            .trim('_', '.', '-')
            .ifEmpty { "tileset" }
        return "$stem.png"
    }

    private fun buildTilesetJson(ts: TileSetDefinition, imageRef: String, effectiveTileCount: Int = ts.tileCount): JsonObject {
        val obj = JsonObject()
        obj.add("firstGid", ts.firstGid)
        obj.add("name", ts.name.ifBlank { "tileset_${ts.firstGid}" })
        obj.add("image", imageRef)
        obj.add("tileWidth", ts.tileWidth)
        obj.add("tileHeight", ts.tileHeight)
        if (ts.margin != 0) obj.add("margin", ts.margin)
        if (ts.spacing != 0) obj.add("spacing", ts.spacing)
        obj.add("columns", ts.columns)
        obj.add("tileCount", effectiveTileCount)
        ts.transparentColor?.takeIf { it.isNotBlank() }?.let { obj.add("transparentColor", it) }

        val interestingIds = sortedSetOf<Int>()
        interestingIds.addAll(ts.blockedTileIds)
        interestingIds.addAll(ts.hoverBlockedTileIds)
        interestingIds.addAll(ts.overCliffBlockedTileIds)
        interestingIds.addAll(ts.resourcePoolTileIds)
        interestingIds.addAll(ts.waterTileIds)
        interestingIds.addAll(ts.waterBridgeTileIds)
        interestingIds.addAll(ts.lavaTileIds)
        interestingIds.addAll(ts.buildingBlockedTileIds)
        interestingIds.addAll(ts.treeTileIds)
        interestingIds.addAll(ts.unitTiles.keys)

        val filteredIds = interestingIds.filter { it in 0 until effectiveTileCount }
        if (filteredIds.isNotEmpty()) {
            val tilesObj = JsonObject()
            for (id in filteredIds) {
                val flags = JsonObject()
                if (id in ts.blockedTileIds) flags.add("blocked", true)
                flags.add("hoverBlocked", id in ts.hoverBlockedTileIds)
                flags.add("overCliffBlocked", id in ts.overCliffBlockedTileIds)
                if (id in ts.waterTileIds) flags.add("water", true)
                if (id in ts.waterBridgeTileIds) flags.add("waterBridge", true)
                if (id in ts.lavaTileIds) flags.add("lava", true)
                if (id in ts.resourcePoolTileIds) flags.add("resourcePool", true)
                if (id in ts.buildingBlockedTileIds) flags.add("blockBuildings", true)
                if (id in ts.treeTileIds) flags.add("tree", true)
                ts.unitTiles[id]?.let { u ->
                    val uObj = JsonObject()
                    uObj.add("unitType", u.unitType)
                    u.team?.let { uObj.add("team", it) }
                    u.variantType?.let { uObj.add("variantType", it) }
                    if (u.isCustomUnit) uObj.add("isCustomUnit", true)
                    flags.add("unit", uObj)
                }
                tilesObj.add(id.toString(), flags)
            }
            obj.add("tiles", tilesObj)
        }
        return obj
    }

    private fun buildObjectsJson(loaded: MapDefinition): String {
        val root = JsonObject()
        root.add("formatVersion", 1)
        val arr = JsonArray()
        var nextUid = 1
        val usedNames = HashSet<String>()

        for ((idx, u) in loaded.startingUnits.withIndex()) {
            val obj = JsonObject()
            obj.add("uid", nextUid++)
            val spawnName = "spawn_${idx + 1}"
            usedNames.add(spawnName)
            obj.add("name", spawnName)
            obj.add("kind", MapObjectKind.SPAWN.wireName)
            val shape = JsonObject()
            shape.add("type", "point")
            shape.add("x", u.worldX)
            shape.add("y", u.worldY)
            obj.add("shape", shape)
            val props = JsonObject()
            props.add("unitType", u.unitType)
            u.team?.let { props.add("team", it) }
            u.variantType?.let { props.add("variantType", it) }
            if (u.isCustomUnit) props.add("isCustomUnit", true)
            obj.add("props", props)
            arr.add(obj)
        }

        for (existing in loaded.mapObjects) {
            val obj = JsonObject()
            obj.add("uid", nextUid++)
            existing.name?.takeIf { usedNames.add(it) }?.let { obj.add("name", it) }
            obj.add("kind", existing.kind.wireName)
            if (existing.tags.isNotEmpty()) {
                val tagsArr = JsonArray()
                existing.tags.forEach { tagsArr.add(it) }
                obj.add("tags", tagsArr)
            }
            obj.add("shape", serializeShape(existing.shape))
            if (existing.props.isNotEmpty()) {
                val props = JsonObject()
                for ((name, value) in existing.props) {
                    when (value) {
                        is MapObjectPropValue.StringValue -> props.add(name, value.value)
                        is MapObjectPropValue.BooleanValue -> props.add(name, value.value)
                        else -> error("Unsupported generated property: $name")
                    }
                }
                obj.add("props", props)
            }
            arr.add(obj)
        }

        root.add("objects", arr)
        return root.toString(Stringify.FORMATTED).replace("\r\n", "\n") + "\n"
    }

    private fun serializeShape(shape: MapObjectShape): JsonObject {
        val s = JsonObject()
        when (shape) {
            is MapObjectShape.Point -> {
                s.add("type", "point")
                s.add("x", shape.x)
                s.add("y", shape.y)
                if (shape.rotation != 0.0) s.add("rotation", shape.rotation)
            }
            is MapObjectShape.Rect -> {
                s.add("type", "rect")
                s.add("x", shape.x)
                s.add("y", shape.y)
                s.add("width", shape.width)
                s.add("height", shape.height)
            }
            is MapObjectShape.Circle -> {
                s.add("type", "circle")
                s.add("x", shape.x)
                s.add("y", shape.y)
                s.add("radius", shape.radius)
            }
            is MapObjectShape.Ellipse -> {
                s.add("type", "ellipse")
                s.add("x", shape.x)
                s.add("y", shape.y)
                s.add("radiusX", shape.radiusX)
                s.add("radiusY", shape.radiusY)
            }
            is MapObjectShape.Polygon -> {
                s.add("type", "polygon")
                val pts = JsonArray()
                shape.points.forEach { p -> pts.add(JsonObject().add("x", p.x).add("y", p.y)) }
                s.add("points", pts)
            }
            is MapObjectShape.Polyline -> {
                s.add("type", "polyline")
                val pts = JsonArray()
                shape.points.forEach { p -> pts.add(JsonObject().add("x", p.x).add("y", p.y)) }
                s.add("points", pts)
            }
        }
        return s
    }

    private fun buildManifestJson(
        packageId: String,
        title: String,
        dependencies: List<String>,
        worldId: String,
        loaded: MapDefinition,
        tilesRel: String,
        objectsRel: String,
        tilesetsJson: JsonArray,
        previewRel: String?,
    ): String {
        val root = JsonObject()
        root.add("formatVersion", 1)
        root.add("id", packageId)
        root.add("title", title)
        val depsArr = JsonArray()
        dependencies.forEach { depsArr.add(it) }
        root.add("dependencies", depsArr)
        root.add("defaultWorld", worldId)
        if (loaded.scriptSources.isNotEmpty()) root.add("entryScript", "scripts/main.rwcmd")
        previewRel?.let { root.add("preview", it) }

        val mergedRules = sortedMapOf<String, String>()
        mergedRules.putAll(loaded.mapProperties)
        mergedRules.putAll(loaded.triggerInfo.properties)
        loaded.triggerInfo.mapType?.let { mergedRules.putIfAbsent("mapType", it) }
        loaded.triggerInfo.fog?.let { mergedRules.putIfAbsent("fog", it) }
        if (loaded.isStrategicAiDisabled) mergedRules["disableAi"] = "true"
        if (mergedRules.isNotEmpty()) {
            val rulesObj = JsonObject()
            for ((k, v) in mergedRules) rulesObj.add(k, v)
            root.add("rulesOverride", rulesObj)
        }

        root.add("tilesets", tilesetsJson)

        val worldObj = JsonObject()
        worldObj.add("id", worldId)
        worldObj.add("width", loaded.widthTiles)
        worldObj.add("height", loaded.heightTiles)
        worldObj.add("tileSize", loaded.tileWidth)
        worldObj.add("tilesFile", tilesRel)
        worldObj.add("objectsFile", objectsRel)
        worldObj.add("wakeOnEnter", false)
        loaded.backgroundColor?.let { worldObj.add("backgroundColor", it) }
        val worldsArr = JsonArray().add(worldObj)
        root.add("worlds", worldsArr)

        return root.toString(Stringify.FORMATTED).replace("\r\n", "\n") + "\n"
    }

    private fun assertSafeRelativeKeys(files: Map<String, ByteArray>) {
        for (rel in files.keys) {
            require(rel.isNotEmpty() && !rel.startsWith("/") && '\\' !in rel && ':' !in rel) {
                "Unsafe package entry path: $rel"
            }
            for (seg in rel.split('/')) {
                require(seg.isNotEmpty() && seg != "." && seg != "..") { "Traversal segment forbidden in entry: $rel" }
                ManagedArchive.checkName(seg)
            }
        }
    }

    private fun writeDirectory(dir: Path, files: Map<String, ByteArray>): String {
        assertSafeRelativeKeys(files)
        require(!Files.isSymbolicLink(dir)) { "Output directory must not be a symbolic link: $dir" }
        Files.createDirectories(dir)
        val realDir = dir.toRealPath()
        val digest = MessageDigest.getInstance("SHA-256")
        for ((rel, bytes) in files) {
            var cur = realDir
            val parts = rel.split('/')
            for (i in 0 until parts.size - 1) {
                cur = cur.resolve(parts[i])
                require(!Files.isSymbolicLink(cur)) { "Output subdirectory must not be a symbolic link: $cur" }
                Files.createDirectories(cur)
            }
            val target = cur.resolve(parts.last()).normalize()
            require(target.startsWith(realDir) && !Files.isSymbolicLink(target)) { "Invalid output path: $rel" }
            Files.write(target, bytes)
            digest.update(rel.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(bytes)
        }
        return toHex(digest.digest())
    }

    private fun writeDeterministicZip(zipFile: Path, files: Map<String, ByteArray>): String {
        assertSafeRelativeKeys(files)
        require(!Files.isSymbolicLink(zipFile)) { "Output archive must not be a symbolic link: $zipFile" }
        zipFile.parent?.let { Files.createDirectories(it) }
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.setLevel(6)
            for ((rel, bytes) in files) {
                val entry = ZipEntry(rel)
                entry.setLastModifiedTime(FIXED_ZIP_MTIME)
                zos.putNextEntry(entry)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        val zipBytes = baos.toByteArray()
        Files.write(zipFile, zipBytes)
        return toHex(MessageDigest.getInstance("SHA-256").digest(zipBytes))
    }

    private fun toHex(bytes: ByteArray): String {
        val alphabet = "0123456789abcdef"
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = alphabet[v ushr 4]
            chars[i * 2 + 1] = alphabet[v and 0x0F]
        }
        return String(chars)
    }

    /** Command-line entrypoint: `--input <src.tmx|.tmj> --output <dst.map> [--format zip|dir] [--tileset-root <dir>] [--id <id>] [--title <title>]`. */
    @JvmStatic
    fun main(args: Array<String>) {
        var input: Path? = null
        var output: Path? = null
        var format: MapPackageOutputFormat? = null
        var id: String? = null
        var title: String? = null
        var preview: Path? = null
        val roots = mutableListOf<Path>()
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--input" -> input = Paths.get(args[++i])
                "--output" -> output = Paths.get(args[++i])
                "--format" -> format = when (args[++i].lowercase(Locale.ROOT)) {
                    "dir", "directory" -> MapPackageOutputFormat.DIRECTORY
                    "zip" -> MapPackageOutputFormat.ZIP
                    else -> error("Unknown --format (expected dir or zip)")
                }
                "--id" -> id = args[++i]
                "--title" -> title = args[++i]
                "--preview" -> preview = Paths.get(args[++i])
                "--tileset-root" -> roots.add(Paths.get(args[++i]))
                else -> error("Unknown argument: ${args[i]}")
            }
            i++
        }
        val src = requireNotNull(input) { "Missing --input <path>" }
        val dst = requireNotNull(output) { "Missing --output <path>" }
        val fmt = format ?: if (Files.isDirectory(dst)) MapPackageOutputFormat.DIRECTORY else MapPackageOutputFormat.ZIP
        val res = transpile(src, dst, fmt, MapTranspileOptions(id, title, tilesetFallbackRoots = roots, previewPngPath = preview))
        println("transpiled=${res.outputPath} format=${res.format} id=${res.packageId} sha256=${res.sha256}")
    }
}
