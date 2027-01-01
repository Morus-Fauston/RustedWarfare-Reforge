package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.client.outgame.SeatPersonality
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.script.RwcmdCompiler
import com.rustedwarfare.reforge.core.sim.script.ScriptCompileResult
import com.rustedwarfare.reforge.core.sim.script.ScriptWorldCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Skirmish TMX scenario builder: maps original unit aliases to the active ContentSet,
 * creates player slots by team, spawns fallback bases if map has none, and records
 * skipped unsupported units/triggers for in-match amber event notices.
 */
internal object TmxSkirmishScenarioBuilder {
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
        val seatAiPersonalities: Map<String, SeatPersonality> = emptyMap(),
    )

    fun resolveUnitTypeId(rawName: String, definitions: Map<String, UnitDefinition>): String? =
        com.rustedwarfare.reforge.core.content.MapUnitNames.resolve(rawName, definitions.keys)

    fun tilesetFallbackRoots(originalDirectory: Path?): List<Path> {
        val roots = mutableListOf<Path>()
        if (originalDirectory != null) {
            val assetsTilesets = originalDirectory.resolve("assets/tilesets").toAbsolutePath().normalize()
            val directTilesets = originalDirectory.resolve("tilesets").toAbsolutePath().normalize()
            if (Files.isDirectory(assetsTilesets)) roots.add(assetsTilesets)
            else if (Files.isDirectory(directTilesets)) roots.add(directTilesets)
            else if (Files.isDirectory(originalDirectory.resolve("bitmaps"))) roots.add(originalDirectory.toAbsolutePath().normalize())
        }
        // The parser opens TSX files and reads PNG sizes before client resolution.
        // Only use the general placeholder directory when there is no original.
        if (roots.isEmpty()) return listOf(TilesetAtlasResolver.placeholderTilesetDir())
        roots.add(TilesetAtlasResolver.demoDeclarations())
        return roots
    }

    private fun stripMapExt(fileName: String): String = when {
        fileName.endsWith(".tmx", ignoreCase = true) || fileName.endsWith(".map", ignoreCase = true) -> fileName.dropLast(4)
        else -> fileName
    }

    fun build(
        mapPath: Path,
        definitions: Map<String, UnitDefinition>,
        originalDirectory: Path? = null,
        displayNameOverride: String? = null,
        launchConfig: SkirmishLaunchConfig? = null,
    ): BuiltSkirmishScenario {
        val absolutePath = mapPath.toAbsolutePath().normalize()
        // A packaged TMX references its own sibling TSX files directly, outside the Steam roots.
        val roots = if (TilesetAtlasResolver.isPackagedMap(absolutePath)) emptyList() else tilesetFallbackRoots(originalDirectory)
        val loadedMap = when (val result = ContentLoader.loadMap(absolutePath, roots)) {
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
        if (definitions.values.none { it.builder != null }) return null
        val required = MaintenanceContract.requiredBuildingTypeIds(definitions)
        if (required.isEmpty()) return null
        val prices = required.associateWith { id ->
            val def = definitions.getValue(id)
            // Upgrade forms declare the full cumulative construction cost, not the last upgrade delta.
            def.siteConstruction?.price
                ?: def.build?.price
                ?: def.nuclearSilo?.kind?.constructionPrice
                ?: standardBuildingMaintenancePrices[id]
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
        if (map.lobby.locked && launchConfig != null) {
            require(!launchConfig.spectatorMode && launchConfig.immutableSeats == map.lobby.initialSeats() &&
                launchConfig.moreRules.spawnAssignment == SkirmishSpawnAssignment.FIXED) { "Map seats are locked" }
        }
        // Direct file launches have no lobby snapshot. Apply authored seats there as well.
        val roster = map.lobby
        val selected = launchConfig ?: if (roster.teams.isEmpty()) null else {
            val slug = stripMapExt(mapPath.fileName.toString())
            SkirmishLaunchConfig(
                mapId = slug, mapSlug = slug, mapDisplayName = displayNameOverride ?: slug, tmxPath = mapPath,
                maxSpawns = roster.teams.size, winMode = SkirmishWinMode.mapFromMapDefinition(map).mode,
                fogMode = SkirmishFogMode.MEMORY, startingCredits = SkirmishStartingCredits.CREDITS_4000,
                moreRules = MoreMatchRules.DEFAULT, seats = roster.initialSeats(),
            )
        }
        val built = prepare(mapPath, map, definitions, displayNameOverride, selected)
        if (map.mapProperties["missionObjects"] != "true") return built
        val rules = map.mapProperties
        val base = built.scenario
        val players = base.players.associateByTo(linkedMapOf()) { it.playerId }
        for (key in rules.keys) {
            if (!key.startsWith("seat.") || !key.endsWith(".present")) continue
            val pid = key.split('.')[1]
            val old = players[pid] ?: Player(pid, PlayerControl.NONE, if (pid == "neutral") pid else "team-${pid.drop(1)}")
            val ally = rules["seat.$pid.ally"]
            players[pid] = if (ally == null) old else old.copy(teamId = "team-$ally")
        }
        val balances = players.keys.associateWith { pid ->
            rules["seat.$pid.credits"]?.toLong() ?: base.economyContract?.initialBalances?.get(pid) ?: DEFAULT_STARTING_CREDITS
        }
        val entry = "scripts/main.rwcmd".takeIf { it in map.scriptSources }
        val program = entry?.let {
            val world = ScriptWorldCatalog("main", mapOf("main" to map.mapObjects))
            when (val result = RwcmdCompiler.compile(it, map.scriptSources, world)) {
                is ScriptCompileResult.Ok -> result.program
                is ScriptCompileResult.Err -> error(result.errors.first().message)
            }
        }
        val matchRules = if ("missionWin" in rules) {
            MatchRulesContract(MatchWinMode.SANDBOX, base.matchRulesContract?.incomeMultiplier ?: 1f)
        } else base.matchRulesContract
        return built.copy(scenario = base.copy(
            players = players.values.toList(), economyContract = EconomyContract(balances), matchRulesContract = matchRules,
            compiledScript = program, scriptSources = map.scriptSources, scriptEntry = entry,
        ))
    }

    private fun prepare(
        mapPath: Path, map: MapDefinition, definitions: Map<String, UnitDefinition>,
        displayNameOverride: String?, launchConfig: SkirmishLaunchConfig?,
    ): BuiltSkirmishScenario {
        if (launchConfig != null) {
            return buildConfiguredSkirmishFromMap(mapPath, map, definitions, displayNameOverride, launchConfig)
        }
        val displayName = displayNameOverride ?: stripMapExt(mapPath.fileName.toString())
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
            if (NeutralSeats.isSystemNeutral(trimmed)) return NeutralSeats.normalizeOwnerId(trimmed)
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
        val orientations = orientations(map)
        val orderedDeclared = map.startingUnits.sortedBy { declared ->
            val resolved = resolveUnitTypeId(declared.unitType, definitions)
            if (resolved != null && definitions[resolved]?.building != null) 0 else 1
        }

        val pzMask = map.playableZoneMask
        val spawnCheckMap = if (pzMask != null && !pzMask.isFullOpen) {
            map.withPlayableZoneMask(null)
        } else {
            map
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
                map = spawnCheckMap,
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
            spawns.add(UnitSpawn("map-u${nextIndex++}", ownerId, resolvedType, position, orientations[declared] ?: 0.0))
        }

        // Ensure p1 has at least one unit (fallback commandCenter + builder if map had none for p1 or none at all)
        if ("missionWin" !in map.mapProperties && spawns.none { it.ownerPlayerId == "p1" }) {
            spawnFallbackBase(map, definitions, "p1", fallbackAnchorForSeat(map, 0, 2), occupiedBuildingCells, spawns, includeBuilder = true) { "map-u${nextIndex++}" }
        }
        if ("missionWin" !in map.mapProperties && spawns.none { it.ownerPlayerId != "p1" && !NeutralSeats.isAnyNeutral(it.ownerPlayerId) }) {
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
        val displayName = displayNameOverride ?: config.mapDisplayName.ifBlank { stripMapExt(mapPath.fileName.toString()) }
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
            if (NeutralSeats.isSystemNeutral(trimmed)) return NeutralSeats.normalizeOwnerId(trimmed)
            val parsedNum = trimmed.toIntOrNull()
            return if (parsedNum != null && parsedNum >= 0) "p${parsedNum + 1}" else "neutral"
        }

        val orientations = orientations(map)
        val orderedDeclared = map.startingUnits.sortedBy { declared ->
            val resolved = resolveUnitTypeId(declared.unitType, definitions)
            if (resolved != null && definitions[resolved]?.building != null) 0 else 1
        }

        val pzMask = map.playableZoneMask
        val spawnCheckMap = if (pzMask != null && !pzMask.isFullOpen) {
            map.withPlayableZoneMask(null)
        } else {
            map
        }
        val selectedType = config.moreRules.startingUnitId
        require(selectedType == null || definitions[selectedType]?.isPickableStartingUnit == true) { "Unknown starting unit" }
        val fixed = "missionWin" in map.mapProperties
        require(!fixed || localPlayerId == null || localPlayerId == "p1") { UiStrings.get("mission.firstSeat") }
        if (fixed || selectedType == null && config.moreRules.startingUnits == SkirmishStartingUnits.MAP_DEFAULT) {
            for (declared in orderedDeclared) {
                val ownerId = mapOwnerForTeamRaw(declared.team) ?: continue
                if (!fixed && !NeutralSeats.isAnyNeutral(ownerId) && ownerId !in activeSeatsByPlayerId) continue
                val resolvedType = resolveUnitTypeId(declared.unitType, definitions)
                if (resolvedType == null) {
                    skippedCounts[declared.unitType] = (skippedCounts[declared.unitType] ?: 0) + 1
                    continue
                }
                val def = definitions.getValue(resolvedType)
                val position = findValidSpawnPosition(
                    map = spawnCheckMap,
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
                spawns.add(UnitSpawn("map-u${nextIndex++}", ownerId, resolvedType, position, orientations[declared] ?: 0.0))
            }
            for ((idx, rs) in resolvedSeats.withIndex()) {
                if (!fixed && spawns.none { it.ownerPlayerId == rs.playerId }) {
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
                if (NeutralSeats.isAnyNeutral(ownerId)) {
                    val resolvedType = resolveUnitTypeId(declared.unitType, definitions) ?: continue
                    val def = definitions.getValue(resolvedType)
                    val position = findValidSpawnPosition(map, def, Position(declared.worldX, declared.worldY), occupiedBuildingCells, searchRadius)
                        ?: continue
                    if (ownerId == "neutral") hasNeutralUnits = true
                    def.building?.let { building ->
                        val geom = ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight, position, building.footprint, building.anchor)
                        if (geom.withinMap) occupiedBuildingCells.addAll(geom.cells)
                    }
                    spawns.add(UnitSpawn("map-u${nextIndex++}", ownerId, resolvedType, position, orientations[declared] ?: 0.0))
                } else if (ownerId in activeSeatsByPlayerId) {
                    val resolvedType = resolveUnitTypeId(declared.unitType, definitions)
                    val isCommandCenter = resolvedType?.let { definitions[it]?.isCommandBase } == true
                    if (isCommandCenter || ownerId !in declaredAnchorsByPlayer) {
                        declaredAnchorsByPlayer[ownerId] = Position(declared.worldX, declared.worldY)
                    }
                }
            }
            for (rs in resolvedSeats) {
                val anchor = declaredAnchorsByPlayer[rs.playerId]
                    ?: fallbackAnchorForSeat(map, rs.spawnNumber - 1, maxOf(poolSize, resolvedSeats.size).coerceAtLeast(2))
                spawnFallbackBase(map, definitions, rs.playerId, anchor, occupiedBuildingCells, spawns, includeBuilder = false, selectedType = selectedType) {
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
            combatContract = CombatContract(config.combatSeed, -1, objectIds, 8L + spawns.size),
            economyContract = EconomyContract(credits),
            maintenanceContract = buildDefaultMaintenanceContract(definitions),
            nukesEnabled = !config.moreRules.noNukes,
            matchRulesContract = MatchRulesContract(
                winMode = config.winMode.toCoreWinMode(),
                incomeMultiplier = config.moreRules.incomeMultiplier.factor,
            ),
        )

        val notices = mutableListOf<String>()
        if (!fixed) config.winConditionFallbackNoticeKey?.let { key ->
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
            seatAiPersonalities = resolvedSeats.associate { it.playerId to it.seat }.personalityChoices(),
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
        selectedType: String? = null,
        nextId: () -> String,
    ) {
        val primaryType = selectedType ?: definitions.values.firstOrNull { it.isCommandBase }?.id ?: definitions.values.firstOrNull { it.building != null }?.id ?: definitions.keys.firstOrNull() ?: return
        val primaryDef = definitions.getValue(primaryType)
        val basePos = findValidSpawnPosition(map, primaryDef, anchor, occupied, maxRadiusTiles = maxOf(map.widthTiles, map.heightTiles))
            ?: if (selectedType == null) return else error("Cannot place starting unit $selectedType for $ownerId")
        primaryDef.building?.let { building ->
            val geom = ConstructionPlacement.footprint(map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight, basePos, building.footprint, building.anchor)
            if (geom.withinMap) occupied.addAll(geom.cells)
        }
        out.add(UnitSpawn(nextId(), ownerId, primaryType, basePos, 0.0))

        if (includeBuilder) {
            fun mobileWorker(def: UnitDefinition) = def.builder != null && def.building == null
            val builderDef = primaryDef.production?.unitTypeIds?.firstNotNullOfOrNull { definitions[it]?.takeIf(::mobileWorker) }
                ?: definitions.values.firstOrNull(::mobileWorker)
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

    private fun orientations(map: MapDefinition): Map<MapStartingUnit, Double> {
        if (map.mapObjects.none { it.kind == MapObjectKind.UNIT }) return emptyMap()
        val result = java.util.IdentityHashMap<MapStartingUnit, Double>()
        val objects = map.mapObjects.filter { it.kind == MapObjectKind.UNIT && !it.preplaced || it.kind == MapObjectKind.SPAWN }
        for ((index, u) in map.startingUnits.withIndex()) {
            result[u] = (objects.getOrNull(index)?.shape as? MapObjectShape.Point)?.rotation ?: 0.0
        }
        return result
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

        candidateAt(baseCol, baseRow)?.let {
            if (def.building == null && map.mapProperties["missionObjects"] == "true" &&
                desired.x >= 0 && desired.y >= 0 && desired.x < map.widthTiles * map.tileWidth && desired.y < map.heightTiles * map.tileHeight
            ) return desired
            return it
        }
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
