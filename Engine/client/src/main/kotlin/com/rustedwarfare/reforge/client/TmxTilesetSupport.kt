package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

/**
 * ADR-013 four-tier tileset image resolver & active-GID scanner.
 *
 * Resolution order:
 * 1. Enabled resource pack override (reforge:tileset/<normalized> or legacy reforge:terrain/<layout>)
 * 2. Direct map/TSX relative imagePath (verified readable file)
 * 3. Configured local original assets tilesets/ directory fallback (private local only)
 * 4. Packaged self-owned public placeholder biome tileset fallback
 */
object TilesetAtlasResolver {
    private val extractedPlaceholdersLock = Any()
    @Volatile
    private var cachedPackagedRoot: Path? = null
    @Volatile
    internal var extractionCountForTest: Int = 0
        private set

    private val placeholderFiles = listOf(
        "base_terrain.png",
        "base_terrain.tsx",
        "units_markers.png",
        "units_markers.tsx",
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

    private val builtInDemoMaps = listOf(
        "river_crossing.tmx" to "River Crossing (2p · Built-in)",
        "volcanic_archipelago.tmx" to "Volcanic Archipelago (2p · Built-in)",
    )

    private val allPackagedSkirmishMapFiles = listOf(
        "river_crossing.tmx",
        "volcanic_archipelago.tmx",
        "ring_atoll.tmx",
    )

    data class BuiltInDemoMap(val id: String, val displayName: String, val path: Path)

    private fun isExtractedRootValid(root: Path?): Boolean {
        if (root == null || !Files.isDirectory(root)) return false
        return Files.isRegularFile(root.resolve("visuals/placeholder/tilesets/grass.png")) &&
            Files.isRegularFile(root.resolve("maps/skirmish/river_crossing.tmx"))
    }

    private fun ensurePackagedRoot(): Path {
        val current = cachedPackagedRoot
        if (isExtractedRootValid(current)) return checkNotNull(current)
        synchronized(extractedPlaceholdersLock) {
            val recheck = cachedPackagedRoot
            if (isExtractedRootValid(recheck)) return checkNotNull(recheck)
            val extracted = extractPackagedRoot()
            cachedPackagedRoot = extracted
            extractionCountForTest++
            return extracted
        }
    }

    fun builtInSkirmishMaps(): List<BuiltInDemoMap> {
        val mapsDir = packagedMapsDir()
        return builtInDemoMaps.map { (file, label) ->
            BuiltInDemoMap(file.removeSuffix(".tmx"), label, mapsDir.resolve(file))
        }
    }

    fun packagedMapsDir(): Path = ensurePackagedRoot().resolve("maps/skirmish")

    fun placeholderTilesetDir(): Path = ensurePackagedRoot().resolve("visuals/placeholder/tilesets")

    /**
     * Deterministically removes the extracted packaged map/tileset cache directory without relying
     * on JVM shutdown file deletion hooks (which do not run on Android process termination and leak entries).
     * Subsequent calls to [placeholderTilesetDir] or [builtInSkirmishMaps] lazily re-extract once.
     */
    fun clearExtractedCache() {
        val rootToDelete: Path?
        synchronized(extractedPlaceholdersLock) {
            rootToDelete = cachedPackagedRoot
            cachedPackagedRoot = null
        }
        if (rootToDelete != null && Files.exists(rootToDelete)) {
            val normalizedRoot = rootToDelete.toAbsolutePath().normalize()
            Files.walk(normalizedRoot).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { entry ->
                    val normalizedEntry = entry.toAbsolutePath().normalize()
                    if (normalizedEntry.startsWith(normalizedRoot)) {
                        Files.deleteIfExists(normalizedEntry)
                    }
                }
            }
        }
        OutGameMapCatalog.invalidateCache()
    }

    internal fun resetExtractionCountForTest() {
        synchronized(extractedPlaceholdersLock) {
            extractionCountForTest = 0
        }
    }

    private fun extractPackagedRoot(): Path {
        val root = Files.createTempDirectory("reforge-maps-tilesets-").toAbsolutePath().normalize()
        val tilesetsDir = Files.createDirectories(root.resolve("visuals/placeholder/tilesets"))
        for (name in placeholderFiles) {
            val stream = TilesetAtlasResolver::class.java.getResourceAsStream("/visuals/placeholder/tilesets/$name")
                ?: error("Missing packaged placeholder tileset resource: /visuals/placeholder/tilesets/$name")
            val target = tilesetsDir.resolve(name)
            stream.use { Files.write(target, it.readBytes()) }
        }
        val mapsDir = Files.createDirectories(root.resolve("maps/skirmish"))
        for (file in allPackagedSkirmishMapFiles) {
            val stream = TilesetAtlasResolver::class.java.getResourceAsStream("/maps/skirmish/$file") ?: continue
            val target = mapsDir.resolve(file)
            stream.use { Files.write(target, it.readBytes()) }
        }
        return root
    }

    /** Collects the set of clean non-zero GIDs referenced across all visual layers of a map. */
    fun collectActiveVisualGids(visualLayers: List<MapVisualLayer>): Set<Int> {
        val active = HashSet<Int>(256)
        for (layer in visualLayers) {
            val raw = layer.rawGids
            for (value in raw) {
                val clean = GroundRules.stripFlipFlags(value)
                if (clean != 0) active.add(clean)
            }
        }
        return active
    }

    /** Resolves which VisualTileAtlas owns a clean GID using Tiled latest-firstgid semantics. */
    fun ownerOf(tileSets: List<VisualTileAtlas>, cleanGid: Int): VisualTileAtlas? {
        if (cleanGid == 0) return null
        var candidate: VisualTileAtlas? = null
        for (atlas in tileSets) {
            if (cleanGid.toLong() >= atlas.firstGid.toLong()) {
                if (candidate == null || atlas.firstGid >= candidate.firstGid) {
                    candidate = atlas
                }
            }
        }
        val chosen = candidate ?: return null
        return if (cleanGid.toLong() < chosen.firstGid.toLong() + chosen.tileCount.toLong()) chosen else null
    }

    /** Normalized GPU texture upload key for deduplicating shared PNGs across multiple tilesets. */
    data class TextureUploadKey(val path: Path, val normalizedTransparentColor: String?)

    fun textureUploadKey(atlas: VisualTileAtlas): TextureUploadKey = TextureUploadKey(
        path = atlas.imagePath.toAbsolutePath().normalize(),
        normalizedTransparentColor = atlas.transparentColor?.trim()?.removePrefix("#")?.lowercase()?.takeIf { it.isNotEmpty() },
    )

    /** Deduplicates active atlases into unique (path, normalizedTransparentColor) GPU upload slots. */
    fun uniqueTextureUploadKeys(atlases: List<VisualTileAtlas>): List<TextureUploadKey> =
        atlases.mapTo(LinkedHashSet()) { textureUploadKey(it) }.toList()

    /** Returns only those atlases that own at least one active non-zero GID across visual layers. */
    fun activeAtlases(tileSets: List<VisualTileAtlas>, activeGids: Set<Int>): List<VisualTileAtlas> {
        if (activeGids.isEmpty()) return emptyList()
        val used = LinkedHashSet<VisualTileAtlas>()
        for (gid in activeGids) {
            ownerOf(tileSets, gid)?.let { used.add(it) }
        }
        return used.toList()
    }

    /**
     * Resolves the image path for a tileset atlas according to ADR-013 four-tier priority:
     * 1. Resource pack override (exact tileset key or legacy layout key)
     * 2. Map/TSX direct image path
     * 3. Configured local original assets tilesets/ fallback
     * 4. Packaged public placeholder biome fallback
     */
    fun resolveAtlasImage(
        atlas: VisualTileAtlas,
        visuals: PreparedVisualAssets?,
        originalTilesetRoot: Path? = null,
    ): ResolvedAtlasImage {
        val normalizedKey = atlas.normalizedResourceKey()
        val legacyLayout = atlas.legacyLayoutOrNull()

        // Tier 1: Enabled resource pack override
        if (visuals != null) {
            val packTilesetId = runCatching { ResourceId.parse(normalizedKey) }.getOrNull()
            val packOverride = packTilesetId?.let { visuals.resolvedImages?.images?.get(it) }
            if (packOverride != null && Files.isRegularFile(packOverride.path)) {
                val declW = packOverride.declaration.frameWidth
                val declH = packOverride.declaration.frameHeight
                val pw = if (declW > 0 && packOverride.pixelWidth % declW == 0) {
                    (atlas.tileWidth * (packOverride.pixelWidth / declW)).coerceAtLeast(1)
                } else {
                    atlas.tileWidth
                }
                val ph = if (declH > 0 && packOverride.pixelHeight % declH == 0) {
                    (atlas.tileHeight * (packOverride.pixelHeight / declH)).coerceAtLeast(1)
                } else {
                    atlas.tileHeight
                }
                return ResolvedAtlasImage(packOverride.path, transparentColor = null, pixelTileWidth = pw, pixelTileHeight = ph, tier = 1)
            }
            if (legacyLayout != null) {
                val resolved = visuals.resolvedImages?.images?.get(ResourceId.parse("reforge:terrain/$legacyLayout"))
                val cols = atlas.columns.coerceAtLeast(1)
                val rows = ((atlas.tileCount + cols - 1) / cols).coerceAtLeast(1)
                if (resolved != null) {
                    require(
                        atlas.columns > 0 && resolved.pixelWidth % atlas.columns == 0 && resolved.pixelHeight % rows == 0 &&
                            resolved.declaration.totalFrames == 1 && resolved.declaration.frameWidth == atlas.columns * atlas.tileWidth &&
                            resolved.declaration.frameHeight == rows * atlas.tileHeight
                    ) { "RESOURCE_PACK_BINDING_INVALID: reforge:terrain/$legacyLayout: Invalid atlas sampling layout" }
                }
                val legacyPath = visuals.terrain[legacyLayout]
                if (legacyPath != null) {
                    return ResolvedAtlasImage(
                        path = legacyPath,
                        transparentColor = null,
                        pixelTileWidth = resolved?.let { it.pixelWidth / cols } ?: atlas.tileWidth,
                        pixelTileHeight = resolved?.let { it.pixelHeight / rows } ?: atlas.tileHeight,
                        tier = 1,
                    )
                }
            }
        }

        // Tier 2: Map/TSX direct relative path
        if (Files.isRegularFile(atlas.imagePath) && Files.isReadable(atlas.imagePath)) {
            return ResolvedAtlasImage(atlas.imagePath, atlas.transparentColor, atlas.pixelTileWidth, atlas.pixelTileHeight, tier = 2)
        }

        // Tier 3: Configured local original assets tilesets/ fallback (safe path containment)
        val effectiveOriginalRoot = originalTilesetRoot ?: visuals?.selection?.originalDirectory?.let { dir ->
            val direct = dir.resolve("assets/tilesets")
            val flat = dir.resolve("tilesets")
            when {
                Files.isDirectory(direct) -> direct
                Files.isDirectory(flat) -> flat
                Files.isDirectory(dir.resolve("bitmaps")) -> dir
                else -> null
            }
        }
        if (effectiveOriginalRoot != null && Files.isDirectory(effectiveOriginalRoot)) {
            val baseNorm = effectiveOriginalRoot.toAbsolutePath().normalize()
            val normalizedRel = atlas.imageSource.replace('\\', '/').trim()
            val fileName = normalizedRel.substringAfterLast('/')
            val safeRel = normalizedRel.takeIf { it.isNotEmpty() && !it.startsWith("/") && !it.contains(":") }
            val safeFile = fileName.takeIf { it.isNotEmpty() && it != "." && it != ".." && !it.contains(":") }
            val candidates = buildList {
                if (safeRel != null) runCatching { baseNorm.resolve(safeRel) }.getOrNull()?.let(::add)
                if (safeFile != null) {
                    runCatching { baseNorm.resolve("bitmaps").resolve(safeFile) }.getOrNull()?.let(::add)
                    runCatching { baseNorm.resolve(safeFile) }.getOrNull()?.let(::add)
                }
            }
            for (candidate in candidates) {
                val norm = candidate.toAbsolutePath().normalize()
                if (norm.startsWith(baseNorm) && !norm.isAbsolute.not() && Files.isRegularFile(norm) && Files.isReadable(norm)) {
                    return ResolvedAtlasImage(norm, atlas.transparentColor, atlas.tileWidth, atlas.tileHeight, tier = 3)
                }
            }
        }

        // Tier 4: Packaged public placeholder biome fallback
        val biomeFile = choosePlaceholderBiomeFile(atlas)
        val fallbackPath = placeholderTilesetDir().resolve(biomeFile)
        return ResolvedAtlasImage(fallbackPath, transparentColor = null, pixelTileWidth = atlas.tileWidth, pixelTileHeight = atlas.tileHeight, tier = 4)
    }

    fun choosePlaceholderBiomeFile(atlas: VisualTileAtlas): String {
        val hint = (atlas.name + " " + atlas.imageSource).lowercase()
        return when {
            "deepwater" in hint || "deep water" in hint -> "deep_water.png"
            "water" in hint -> "shallow_water.png"
            "lava" in hint -> "lava.png"
            "snow" in hint || "ice" in hint -> "snow.png"
            "sand" in hint || "dust" in hint -> "sand.png"
            "bridge" in hint -> "bridge.png"
            "mountain" in hint || "stone" in hint || "rock" in hint -> "mountain.png"
            "ridge" in hint || "cliff" in hint -> "ridge.png"
            "dirt" in hint -> "dirt.png"
            "misc" in hint || "decoration" in hint -> "misc.png"
            else -> "grass.png"
        }
    }

    data class ResolvedAtlasImage(
        val path: Path,
        val transparentColor: String?,
        val pixelTileWidth: Int,
        val pixelTileHeight: Int,
        val tier: Int,
    )
}

/**
 * Skirmish TMX scenario builder: maps original unit aliases to the active ContentSet,
 * creates player slots by team, spawns fallback bases if map has none, and records
 * skipped unsupported units/triggers for in-match amber event notices.
 */
object TmxSkirmishScenarioBuilder {
    const val DEFAULT_STARTING_CREDITS: Long = 4000L
    private const val INFINITE_SANDBOX_CREDITS: Long = 999_999_999L

    data class BuiltSkirmishScenario(
        val scenario: Scenario,
        val mapPath: Path,
        val displayName: String,
        val skippedUnitTypes: Map<String, Int>,
        val ignoredTriggerCount: Int,
        val startupNotices: List<String>,
        val localPlayerId: String? = "p1",
        val playerColorOverrides: Map<String, Int> = emptyMap(),
        val seatDisplayNames: Map<String, String> = emptyMap(),
        val seatAiDifficulties: Map<String, SkirmishAiDifficulty> = emptyMap(),
    )

    private val originalUnitAliases: Map<String, String> = mapOf(
        "commandcenter" to "commandCenter",
        "builder" to "builder",
        "tank" to "c_tank",
        "c_tank" to "c_tank",
        "turret" to "c_turret_t1",
        "turret_t1" to "c_turret_t1",
        "c_turret_t1" to "c_turret_t1",
        "turret_artillery" to "c_turret_t1_artillery",
        "turret_t2" to "c_turret_t2_gun",
        "laserdefence" to "laserDefence",
        "laserdefense" to "laserDefence",
        "repairbay" to "repairbay",
        "extractor" to "extractorT1",
        "extractort1" to "extractorT1",
        "extractort2" to "extractorT2",
        "extractort3" to "extractorT3",
        "fabricator" to "fabricatorT1",
        "fabricatort1" to "fabricatorT1",
        "fabricatort2" to "fabricatorT2",
        "fabricatort3" to "fabricatorT3",
        "landfactory" to "landFactory",
        "airfactory" to "airFactory",
        "airfactoryt2" to "airFactoryT2",
        "seafactory" to "seaFactory",
        "seafactoryt2" to "seaFactoryT2",
        "mechfactory" to "mechFactory",
        "mechfactoryt2" to "mechFactoryT2",
        "experimentallandfactory" to "experimentalLandFactory",
        "hovertank" to "hoverTank",
        "helicopter" to "helicopter",
        "amphibiousjet" to "amphibiousJet",
        "dropship" to "dropship",
        "hovercraft" to "hovercraft",
        "gunboat" to "gunboat",
        "battleship" to "heavyBattleship",
        "heavybattleship" to "heavyBattleship",
        "attacksubmarine" to "attackSubmarine",
        "modularspider" to "modularSpider",
        "experimentalspider" to "modularSpider",
        "bomber" to "bomber",
        "aabeamgunship" to "aaBeamGunship",
        "mechbunker" to "mechBunker",
        "mechengineer" to "mechEngineer",
        "mechflame" to "mechFlame",
        "heavymech" to "mechHeavyMissile",
        "scoutbot" to "robotCrab",
        "nautilussubmarine" to "nautilusSubmarine",
        "nukelauncher" to "nukeLauncherC",
        "antinukelauncher" to "antiNukeLauncherC",
    )

    fun resolveUnitTypeId(rawName: String, definitions: Map<String, UnitDefinition>): String? {
        if (rawName in definitions) return rawName
        val lower = rawName.trim().lowercase()
        originalUnitAliases[lower]?.takeIf { it in definitions }?.let { return it }
        definitions.keys.firstOrNull { it.equals(rawName.trim(), ignoreCase = true) }?.let { return it }
        return null
    }

    fun tilesetFallbackRoots(originalDirectory: Path?): List<Path> {
        val roots = mutableListOf<Path>()
        if (originalDirectory != null) {
            val assetsTilesets = originalDirectory.resolve("assets/tilesets").toAbsolutePath().normalize()
            val directTilesets = originalDirectory.resolve("tilesets").toAbsolutePath().normalize()
            if (Files.isDirectory(assetsTilesets)) roots.add(assetsTilesets)
            else if (Files.isDirectory(directTilesets)) roots.add(directTilesets)
            else if (Files.isDirectory(originalDirectory.resolve("bitmaps"))) roots.add(originalDirectory.toAbsolutePath().normalize())
        }
        roots.add(TilesetAtlasResolver.placeholderTilesetDir())
        return roots
    }

    fun build(
        mapPath: Path,
        definitions: Map<String, UnitDefinition>,
        originalDirectory: Path? = null,
        displayNameOverride: String? = null,
        launchConfig: SkirmishLaunchConfig? = null,
    ): BuiltSkirmishScenario {
        val absolutePath = mapPath.toAbsolutePath().normalize()
        val loadedMap = when (val result = ContentLoader.loadMap(absolutePath, tilesetFallbackRoots(originalDirectory))) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> error(result.error.describe())
        }
        return buildFromMap(absolutePath, loadedMap, definitions, displayNameOverride, launchConfig)
    }

    private val standardBuildingMaintenancePrices: Map<String, Long> = mapOf(
        "commandCenter" to 3000L,
        "landFactory" to 700L,
        "laserDefence" to 1200L,
        "c_turret_t1" to 500L,
        "c_turret_t2_gun" to 1500L,
        "c_turret_t1_artillery" to 2100L,
        "extractorT1" to 700L,
        "extractorT2" to 2100L,
        "extractorT3" to 6100L,
        "fabricatorT1" to 2200L,
        "fabricatorT2" to 6600L,
        "fabricatorT3" to 14100L,
        "repairbay" to 1500L,
        "seaFactory" to 1000L,
        "seaFactoryT2" to 3000L,
        "mechFactory" to 1000L,
        "mechFactoryT2" to 5000L,
        "airFactory" to 1000L,
        "airFactoryT2" to 2500L,
        "experimentalLandFactory" to 11000L,
    )

    fun buildDefaultMaintenanceContract(definitions: Map<String, UnitDefinition>): MaintenanceContract? {
        if (definitions["builder"]?.builder == null) return null
        val required = MaintenanceContract.requiredBuildingTypeIds(definitions)
        if (required.isEmpty()) return null
        val prices = required.associateWith { id ->
            val def = definitions.getValue(id)
            def.nuclearSilo?.kind?.constructionPrice
                ?: standardBuildingMaintenancePrices[id]
                ?: def.siteConstruction?.price
                ?: def.construction?.price
                ?: def.build?.price
                ?: 500L
        }
        return MaintenanceContract(prices)
    }

    fun buildFromMap(
        mapPath: Path,
        map: MapDefinition,
        definitions: Map<String, UnitDefinition>,
        displayNameOverride: String? = null,
        launchConfig: SkirmishLaunchConfig? = null,
    ): BuiltSkirmishScenario {
        if (launchConfig != null) {
            return buildConfiguredSkirmishFromMap(mapPath, map, definitions, displayNameOverride, launchConfig)
        }
        val displayName = displayNameOverride ?: mapPath.fileName.toString().removeSuffix(".tmx")
        val skippedCounts = linkedMapOf<String, Int>()
        val spawns = mutableListOf<UnitSpawn>()
        val occupiedBuildingCells = linkedSetOf<Pair<Int, Int>>()
        val playersByTeamKey = linkedMapOf<String, Player>()

        fun ensurePlayer(teamRaw: String?): String {
            val trimmed = teamRaw?.trim()?.lowercase()
            if (trimmed == null || trimmed.isEmpty() || trimmed == "none" || trimmed == "-1") {
                return playersByTeamKey.getOrPut("neutral") {
                    Player("neutral", PlayerControl.NONE, "neutral")
                }.playerId
            }
            val parsedNum = trimmed.toIntOrNull()
            return if (parsedNum != null && parsedNum >= 0) {
                val key = "team-$parsedNum"
                playersByTeamKey.getOrPut(key) {
                    val pid = "p${parsedNum + 1}"
                    val control = if (parsedNum == 0) PlayerControl.LOCAL else PlayerControl.NONE
                    Player(pid, control, "team-${parsedNum + 1}")
                }.playerId
            } else {
                playersByTeamKey.getOrPut("neutral") {
                    Player("neutral", PlayerControl.NONE, "neutral")
                }.playerId
            }
        }

        // Always ensure local player p1 and at least one opponent p2 exist.
        ensurePlayer("0")
        ensurePlayer("1")

        val searchRadius = maxOf(16, maxOf(map.widthTiles, map.heightTiles) / 3)
        // Place all buildings before mobile units so BuildingTerrain.initial never sees a mobile unit inside a later building footprint.
        val orderedDeclared = map.startingUnits.sortedBy { declared ->
            val resolved = resolveUnitTypeId(declared.unitType, definitions)
            if (resolved != null && definitions[resolved]?.building != null) 0 else 1
        }

        var nextIndex = 1
        for (declared in orderedDeclared) {
            val resolvedType = resolveUnitTypeId(declared.unitType, definitions)
            if (resolvedType == null) {
                skippedCounts[declared.unitType] = (skippedCounts[declared.unitType] ?: 0) + 1
                continue
            }
            val def = definitions.getValue(resolvedType)
            val ownerId = ensurePlayer(declared.team)
            val position = findValidSpawnPosition(
                map = map,
                def = def,
                desired = Position(declared.worldX, declared.worldY),
                occupied = occupiedBuildingCells,
                maxRadiusTiles = searchRadius,
            )
            if (position == null) {
                skippedCounts[declared.unitType] = (skippedCounts[declared.unitType] ?: 0) + 1
                continue
            }
            def.building?.let { building ->
                val geom = ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight, position, building.footprint, building.anchor)
                if (geom.withinMap) occupiedBuildingCells.addAll(geom.cells)
            }
            spawns.add(UnitSpawn("map-u${nextIndex++}", ownerId, resolvedType, position, 0.0))
        }

        // Ensure p1 has at least one unit (fallback commandCenter + builder if map had none for p1 or none at all)
        if (spawns.none { it.ownerPlayerId == "p1" }) {
            spawnFallbackBase(map, definitions, "p1", fallbackAnchorForSeat(map, 0, 2), occupiedBuildingCells, spawns, includeBuilder = true) { "map-u${nextIndex++}" }
        }
        if (spawns.none { it.ownerPlayerId != "p1" && it.ownerPlayerId != "neutral" }) {
            spawnFallbackBase(map, definitions, "p2", fallbackAnchorForSeat(map, 1, 2), occupiedBuildingCells, spawns, includeBuilder = true) { "map-u${nextIndex++}" }
        }

        val players = playersByTeamKey.values.toList()
        val objectIds = spawns.mapIndexed { idx, spawn -> spawn.unitId to (8L + idx) }.toMap()
        val credits = players.associate { player ->
            player.playerId to if (player.playerId == "neutral") 0L else DEFAULT_STARTING_CREDITS
        }
        val scenario = Scenario(
            scenarioId = "tmx-skirmish:${VisualTileAtlas.normalizeAtlasKey(displayName)}",
            map = map,
            unitDefinitions = definitions,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(12345, -1, objectIds, 8L + spawns.size),
            economyContract = EconomyContract(credits),
            maintenanceContract = buildDefaultMaintenanceContract(definitions),
        )

        val notices = mutableListOf<String>()
        val skippedUnitTotal = skippedCounts.values.sum()
        val ignoredTriggers = map.triggerInfo.ignoredObjectCount
        if (skippedUnitTotal > 0 || ignoredTriggers > 0) {
            val parts = mutableListOf<String>()
            if (skippedUnitTotal > 0) parts.add("$skippedUnitTotal 个暂未支持的地图单位")
            if (ignoredTriggers > 0) parts.add("$ignoredTriggers 个触发器对象")
            notices.add("已跳过 " + parts.joinToString("与"))
        }

        return BuiltSkirmishScenario(
            scenario = scenario,
            mapPath = mapPath,
            displayName = displayName,
            skippedUnitTypes = Collections.unmodifiableMap(LinkedHashMap(skippedCounts)),
            ignoredTriggerCount = ignoredTriggers,
            startupNotices = Collections.unmodifiableList(notices),
            localPlayerId = "p1",
        )
    }

    private fun buildConfiguredSkirmishFromMap(
        mapPath: Path,
        map: MapDefinition,
        definitions: Map<String, UnitDefinition>,
        displayNameOverride: String?,
        config: SkirmishLaunchConfig,
    ): BuiltSkirmishScenario {
        val displayName = displayNameOverride ?: config.mapDisplayName.ifBlank { mapPath.fileName.toString().removeSuffix(".tmx") }
        val seats = config.immutableSeats
        val poolSize = maxOf(config.maxSpawns, seats.maxOf { it.spawnPoint }).coerceIn(seats.size, MatchSeatConfig.MAX_SEATS)
        val assignedSpawns: List<Int> = when (config.moreRules.spawnAssignment) {
            SkirmishSpawnAssignment.FIXED -> seats.map { it.spawnPoint }
            SkirmishSpawnAssignment.RANDOM -> {
                val pool = (1..poolSize).toMutableList()
                Collections.shuffle(pool, java.util.Random(config.randomSeed))
                pool.take(seats.size)
            }
        }

        data class ResolvedSeat(
            val seat: MatchSeatConfig,
            val spawnNumber: Int,
            val playerId: String,
            val control: PlayerControl,
            val teamId: String,
            val colorRgb: Int,
            val displayName: String,
        )

        val resolvedSeats = seats.mapIndexed { idx, seat ->
            val spawnNum = assignedSpawns[idx]
            val pid = "p$spawnNum"
            val control = when (seat.kind) {
                MatchSeatKind.LOCAL_HUMAN -> PlayerControl.LOCAL
                MatchSeatKind.AI -> PlayerControl.AI
                MatchSeatKind.REMOTE_HUMAN -> PlayerControl.NONE
            }
            ResolvedSeat(
                seat = seat,
                spawnNumber = spawnNum,
                playerId = pid,
                control = control,
                teamId = "team-${seat.teamLabel}",
                colorRgb = MatchPlayerColors.PALETTE_RGB[seat.colorIndex],
                displayName = seat.displayName(),
            )
        }.sortedBy { it.spawnNumber }

        val activeSeatsByPlayerId = resolvedSeats.associateBy { it.playerId }
        val localPlayerId: String? = resolvedSeats.firstOrNull { it.seat.kind == MatchSeatKind.LOCAL_HUMAN }?.playerId
        val colorOverrides = LinkedHashMap<String, Int>().apply {
            for (rs in resolvedSeats) put(rs.playerId, rs.colorRgb)
        }
        val seatNames = LinkedHashMap<String, String>().apply {
            for (rs in resolvedSeats) put(rs.playerId, rs.displayName)
        }
        val seatAiDifficulties = LinkedHashMap<String, SkirmishAiDifficulty>().apply {
            for (rs in resolvedSeats) {
                if (rs.seat.kind == MatchSeatKind.AI) {
                    put(rs.playerId, rs.seat.aiDifficulty)
                }
            }
        }

        val skippedCounts = linkedMapOf<String, Int>()
        val spawns = mutableListOf<UnitSpawn>()
        val occupiedBuildingCells = linkedSetOf<Pair<Int, Int>>()
        var hasNeutralUnits = false
        val searchRadius = maxOf(16, maxOf(map.widthTiles, map.heightTiles) / 3)
        var nextIndex = 1

        fun mapOwnerForTeamRaw(teamRaw: String?): String? {
            val trimmed = teamRaw?.trim()?.lowercase()
            if (trimmed == null || trimmed.isEmpty() || trimmed == "none" || trimmed == "-1") return "neutral"
            val parsedNum = trimmed.toIntOrNull()
            return if (parsedNum != null && parsedNum >= 0) "p${parsedNum + 1}" else "neutral"
        }

        val orderedDeclared = map.startingUnits.sortedBy { declared ->
            val resolved = resolveUnitTypeId(declared.unitType, definitions)
            if (resolved != null && definitions[resolved]?.building != null) 0 else 1
        }

        if (config.moreRules.startingUnits == SkirmishStartingUnits.MAP_DEFAULT) {
            for (declared in orderedDeclared) {
                val ownerId = mapOwnerForTeamRaw(declared.team) ?: continue
                if (ownerId != "neutral" && ownerId !in activeSeatsByPlayerId) continue
                val resolvedType = resolveUnitTypeId(declared.unitType, definitions)
                if (resolvedType == null) {
                    skippedCounts[declared.unitType] = (skippedCounts[declared.unitType] ?: 0) + 1
                    continue
                }
                val def = definitions.getValue(resolvedType)
                val position = findValidSpawnPosition(
                    map = map,
                    def = def,
                    desired = Position(declared.worldX, declared.worldY),
                    occupied = occupiedBuildingCells,
                    maxRadiusTiles = searchRadius,
                )
                if (position == null) {
                    skippedCounts[declared.unitType] = (skippedCounts[declared.unitType] ?: 0) + 1
                    continue
                }
                if (ownerId == "neutral") hasNeutralUnits = true
                def.building?.let { building ->
                    val geom = ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight, position, building.footprint, building.anchor)
                    if (geom.withinMap) occupiedBuildingCells.addAll(geom.cells)
                }
                spawns.add(UnitSpawn("map-u${nextIndex++}", ownerId, resolvedType, position, 0.0))
            }
            for ((idx, rs) in resolvedSeats.withIndex()) {
                if (spawns.none { it.ownerPlayerId == rs.playerId }) {
                    val anchor = fallbackAnchorForSeat(map, rs.spawnNumber - 1, maxOf(poolSize, resolvedSeats.size).coerceAtLeast(2))
                    spawnFallbackBase(map, definitions, rs.playerId, anchor, occupiedBuildingCells, spawns, includeBuilder = true) {
                        "map-u${nextIndex++}"
                    }
                }
            }
        } else {
            // STANDARD_BASE: keep neutral map props if any; spawn exactly 1 Command Center per active seat at its map base/first-unit anchor.
            val declaredAnchorsByPlayer = LinkedHashMap<String, Position>()
            for (declared in map.startingUnits) {
                val ownerId = mapOwnerForTeamRaw(declared.team) ?: continue
                if (ownerId == "neutral") {
                    val resolvedType = resolveUnitTypeId(declared.unitType, definitions) ?: continue
                    val def = definitions.getValue(resolvedType)
                    val position = findValidSpawnPosition(map, def, Position(declared.worldX, declared.worldY), occupiedBuildingCells, searchRadius)
                        ?: continue
                    hasNeutralUnits = true
                    def.building?.let { building ->
                        val geom = ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight, position, building.footprint, building.anchor)
                        if (geom.withinMap) occupiedBuildingCells.addAll(geom.cells)
                    }
                    spawns.add(UnitSpawn("map-u${nextIndex++}", "neutral", resolvedType, position, 0.0))
                } else if (ownerId in activeSeatsByPlayerId) {
                    val resolvedType = resolveUnitTypeId(declared.unitType, definitions)
                    val isCommandCenter = resolvedType?.equals("commandCenter", ignoreCase = true) == true ||
                        declared.unitType.trim().equals("commandCenter", ignoreCase = true)
                    if (isCommandCenter || ownerId !in declaredAnchorsByPlayer) {
                        declaredAnchorsByPlayer[ownerId] = Position(declared.worldX, declared.worldY)
                    }
                }
            }
            for (rs in resolvedSeats) {
                val anchor = declaredAnchorsByPlayer[rs.playerId]
                    ?: fallbackAnchorForSeat(map, rs.spawnNumber - 1, maxOf(poolSize, resolvedSeats.size).coerceAtLeast(2))
                spawnFallbackBase(map, definitions, rs.playerId, anchor, occupiedBuildingCells, spawns, includeBuilder = false) {
                    "map-u${nextIndex++}"
                }
            }
        }

        val players = buildList {
            for (rs in resolvedSeats) {
                add(Player(rs.playerId, rs.control, rs.teamId))
            }
            if (hasNeutralUnits) {
                add(Player("neutral", PlayerControl.NONE, "neutral"))
            }
        }
        val startingCreditAmount = if (config.startingCredits == SkirmishStartingCredits.INFINITE) {
            INFINITE_SANDBOX_CREDITS
        } else {
            config.startingCredits.amount.coerceAtLeast(0L)
        }
        val credits = players.associate { p ->
            p.playerId to if (p.playerId == "neutral") 0L else startingCreditAmount
        }
        val objectIds = spawns.mapIndexed { idx, spawn -> spawn.unitId to (8L + idx) }.toMap()
        val scenario = Scenario(
            scenarioId = "tmx-skirmish:${VisualTileAtlas.normalizeAtlasKey(displayName)}",
            map = map,
            unitDefinitions = definitions,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = config.fogMode.toCurrentSandboxMode().let { sbMode ->
                SandboxOptions(mode = sbMode, shareAlliedVision = config.moreRules.sharedVision).knowledgeRules()
            },
            combatContract = CombatContract(12345, -1, objectIds, 8L + spawns.size),
            economyContract = EconomyContract(credits),
            maintenanceContract = buildDefaultMaintenanceContract(definitions),
            nukesEnabled = !config.moreRules.noNukes,
            matchRulesContract = MatchRulesContract(
                winMode = config.winMode.toCoreWinMode(),
                incomeMultiplier = config.moreRules.incomeMultiplier.factor,
            ),
        )

        val notices = mutableListOf<String>()
        config.winConditionFallbackNoticeKey?.let { key ->
            notices += UiStrings.get(key)
        }
        val skippedUnitTotal = skippedCounts.values.sum()
        val ignoredTriggers = map.triggerInfo.ignoredObjectCount
        if (skippedUnitTotal > 0 || ignoredTriggers > 0) {
            val parts = mutableListOf<String>()
            if (skippedUnitTotal > 0) parts.add("$skippedUnitTotal 个暂未支持的地图单位")
            if (ignoredTriggers > 0) parts.add("$ignoredTriggers 个触发器对象")
            notices.add("已跳过 " + parts.joinToString("与"))
        }

        return BuiltSkirmishScenario(
            scenario = scenario,
            mapPath = mapPath,
            displayName = displayName,
            skippedUnitTypes = Collections.unmodifiableMap(LinkedHashMap(skippedCounts)),
            ignoredTriggerCount = ignoredTriggers,
            startupNotices = Collections.unmodifiableList(notices),
            localPlayerId = localPlayerId,
            playerColorOverrides = Collections.unmodifiableMap(colorOverrides),
            seatDisplayNames = Collections.unmodifiableMap(seatNames),
            seatAiDifficulties = Collections.unmodifiableMap(seatAiDifficulties),
        )
    }

    /**
     * Single source of truth shared by both the lobby map preview ([TacticalBattlefieldPreviewActor])
     * and runtime skirmish scenario generation when placing synthetic spawns beyond a map's authored
     * player count (`ENG-P025-009` WYSIWYG spawn parity).
     */
    internal fun resolveSyntheticSpawnPosition(
        map: MapDefinition,
        indexZeroBased: Int,
        totalSpawns: Int,
    ): Position {
        val w = map.widthTiles.coerceAtLeast(1)
        val h = map.heightTiles.coerceAtLeast(1)
        val worldW = w.toDouble() * map.tileWidth
        val worldH = h.toDouble() * map.tileHeight
        val raw = if (totalSpawns <= 2) {
            if (Math.floorMod(indexZeroBased, 2) == 0) {
                Position(worldW * 0.20, worldH * 0.25)
            } else {
                Position(worldW * 0.80, worldH * 0.75)
            }
        } else {
            val slot = Math.floorMod(indexZeroBased, totalSpawns)
            val angle = -Math.PI * 0.5 + (2.0 * Math.PI * slot.toDouble() / totalSpawns.toDouble())
            val cx = worldW * (0.50 + 0.34 * kotlin.math.cos(angle)).coerceIn(0.08, 0.92)
            val cy = worldH * (0.50 + 0.34 * kotlin.math.sin(angle)).coerceIn(0.08, 0.92)
            Position(cx, cy)
        }
        val c0 = (raw.x / map.tileWidth).toInt().coerceIn(1, maxOf(1, w - 2))
        val r0 = (raw.y / map.tileHeight).toInt().coerceIn(1, maxOf(1, h - 2))
        fun fitsLandBase3x3(col: Int, row: Int): Boolean {
            if (col !in 1 until (w - 1) || row !in 1 until (h - 1)) return false
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (map.isFoundationBlocked(col + dx, row + dy, MovementType.LAND)) return false
                }
            }
            return true
        }
        if (fitsLandBase3x3(c0, r0)) {
            return Position((c0 + 0.5) * map.tileWidth, (r0 + 0.5) * map.tileHeight)
        }
        val maxR = maxOf(w, h)
        for (rad in 1..maxR) {
            for (dy in -rad..rad) {
                for (dx in -rad..rad) {
                    if (kotlin.math.abs(dx) != rad && kotlin.math.abs(dy) != rad) continue
                    val cc = c0 + dx
                    val rr = r0 + dy
                    if (fitsLandBase3x3(cc, rr)) {
                        return Position((cc + 0.5) * map.tileWidth, (rr + 0.5) * map.tileHeight)
                    }
                }
            }
        }
        return Position(
            raw.x.coerceIn(map.tileWidth * 3.0, (worldW - map.tileWidth * 3.0).coerceAtLeast(map.tileWidth * 3.0)),
            raw.y.coerceIn(map.tileHeight * 3.0, (worldH - map.tileHeight * 3.0).coerceAtLeast(map.tileHeight * 3.0)),
        )
    }

    /**
     * Normalized `(0..1, 0..1)` projection of [resolveSyntheticSpawnPosition], shared by both
     * [TacticalBattlefieldPreviewActor] and [MatchLoadingScreen] so lobby, loading card, and runtime
     * spawns stay 100% WYSIWYG-consistent (`ENG-P025-009`).
     */
    internal fun resolveNormalizedSyntheticSpawn(
        map: MapDefinition,
        indexZeroBased: Int,
        totalSpawns: Int,
    ): Pair<Float, Float> {
        val worldW = (map.widthTiles * map.tileWidth).coerceAtLeast(1).toFloat()
        val worldH = (map.heightTiles * map.tileHeight).coerceAtLeast(1).toFloat()
        val pos = resolveSyntheticSpawnPosition(map, indexZeroBased, totalSpawns)
        return (pos.x.toFloat() / worldW).coerceIn(0.02f, 0.98f) to
            (pos.y.toFloat() / worldH).coerceIn(0.02f, 0.98f)
    }

    private fun fallbackAnchorForSeat(map: MapDefinition, indexZeroBased: Int, totalSpawns: Int): Position =
        resolveSyntheticSpawnPosition(map, indexZeroBased, totalSpawns)

    private fun spawnFallbackBase(
        map: MapDefinition,
        definitions: Map<String, UnitDefinition>,
        ownerId: String,
        anchor: Position,
        occupied: MutableSet<Pair<Int, Int>>,
        out: MutableList<UnitSpawn>,
        includeBuilder: Boolean = true,
        nextId: () -> String,
    ) {
        val primaryType = definitions["commandCenter"]?.id ?: definitions.values.firstOrNull { it.building != null }?.id ?: definitions.keys.firstOrNull() ?: return
        val primaryDef = definitions.getValue(primaryType)
        val basePos = findValidSpawnPosition(map, primaryDef, anchor, occupied, maxRadiusTiles = maxOf(map.widthTiles, map.heightTiles))
            ?: return
        primaryDef.building?.let { building ->
            val geom = ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight, basePos, building.footprint, building.anchor)
            if (geom.withinMap) occupied.addAll(geom.cells)
        }
        out.add(UnitSpawn(nextId(), ownerId, primaryType, basePos, 0.0))

        if (includeBuilder) {
            val builderDef = definitions["builder"] ?: definitions.values.firstOrNull { it.builder != null && it.building == null }
            if (builderDef != null) {
                val builderPos = findValidSpawnPosition(
                    map, builderDef, Position(basePos.x + map.tileWidth * 3.0, basePos.y), occupied, maxRadiusTiles = 10,
                )
                if (builderPos != null) {
                    out.add(UnitSpawn(nextId(), ownerId, builderDef.id, builderPos, 0.0))
                }
            }
        }
    }

    private fun findValidSpawnPosition(
        map: MapDefinition,
        def: UnitDefinition,
        desired: Position,
        occupied: Set<Pair<Int, Int>>,
        maxRadiusTiles: Int = 8,
    ): Position? {
        val baseCol = (desired.x / map.tileWidth).toInt().coerceIn(0, map.widthTiles - 1)
        val baseRow = (desired.y / map.tileHeight).toInt().coerceIn(0, map.heightTiles - 1)

        fun candidateAt(col: Int, row: Int): Position? {
            if (col !in 0 until map.widthTiles || row !in 0 until map.heightTiles) return null
            val pos = Position((col + 0.5) * map.tileWidth, (row + 0.5) * map.tileHeight)
            val building = def.building
            if (building != null) {
                if (building.requiresResourcePool && !map.isResourcePool(col, row)) return null
                val geom = try {
                    ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight, pos, building.footprint, building.anchor)
                } catch (_: IllegalArgumentException) {
                    return null
                }
                if (!geom.withinMap) return null
                for (cell in geom.cells) {
                    if ((!building.requiresResourcePool && map.isFoundationBlocked(cell.first, cell.second, def.foundationMovementType)) || cell in occupied) {
                        return null
                    }
                }
                return pos
            } else {
                if (def.movement.type != MovementType.AIR) {
                    if ((col to row) in occupied) return null
                    val blocked = when (def.movement.type) {
                        MovementType.WATER -> map.waterBlocking.isBlocked(col, row)
                        MovementType.HOVER -> map.hoverBlocking.isBlocked(col, row)
                        MovementType.OVER_CLIFF -> map.overCliffBlocking.isBlocked(col, row)
                        MovementType.OVER_CLIFF_WATER -> map.overCliffWaterBlocking.isBlocked(col, row)
                        else -> map.blocking.isBlocked(col, row)
                    }
                    if (blocked) return null
                }
                return pos
            }
        }

        candidateAt(baseCol, baseRow)?.let { return it }
        for (radius in 1..maxRadiusTiles) {
            for (dy in -radius..radius) {
                for (dx in -radius..radius) {
                    if (kotlin.math.abs(dx) != radius && kotlin.math.abs(dy) != radius) continue
                    candidateAt(baseCol + dx, baseRow + dy)?.let { return it }
                }
            }
        }
        return null
    }
}
