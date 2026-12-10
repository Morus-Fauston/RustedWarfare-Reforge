package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max

/**
 * Data-driven 3-column *Unit Exhibition Gallery* (`展览长廊`, ENG-P020-005 / SPEC §4.5):
 *
 * - Partitions **100% of unit definitions** in the active content pack into 6 capability-driven
 *   zones with **zero unit-ID hardcoding** (only excluding synthetic P016 benchmark helper clones),
 *   so Phase VI-B (`ENG-P019`) automatically expands to all 112 units on the exact same layout.
 * - Generates 3 synchronized inspection columns per exhibited unit row:
 *   - **Column A (Static 陈列)**: Canonical `90°` silhouette; submersible & amphibious-jet units
 *     simultaneously display surfaced/airborne AND submerged (`-8.0` / `-10.0`) poses side-by-side;
 *     modular attachment chassis display both mounted weapon loadouts and individual module pedestals.
 *   - **Column B (Patrol 往复巡航)**: Continuous back-and-forth lane patrol showcasing capsule hulls,
 *     mech leg gait, `rotateWithBody` turret chassis sync, `canTurnInPlace = false` moving-arc turns,
 *     and 4-stage `linearThrottle` braking.
 *   - **Column C (Live Fire 不死靶实弹射击)**: Dedicated `immortalTarget` dummy matched dynamically to
 *     each weapon's domain (land / surface-water / airborne / underwater) so armed units aim, fire
 *     live projectiles/beams/torpedoes/bombs, recoil, and hold stable showcase firing lanes.
 */
object UnitExhibitionGallery {
    const val SCENE_ID: String = "unit-exhibition-gallery"

    private val SYNTHETIC_BENCHMARK_IDS: Set<String> = setOf(
        "fast_scout",
        "slow_heavy",
        "escort_gunboat",
        "escort_battleship",
        "fast_ranged_light",
        "heavy_vanguard",
    )

    enum class Zone(val index: Int, val label: String) {
        BUILDINGS(1, "Command & Economy Buildings / 指挥与经济建筑"),
        LAND_VEHICLES(2, "Land & Hover Line / 陆军与气垫产线"),
        MECHS(3, "Mech Line / 机甲产线"),
        AIR_FORCE(4, "Air Force Line / 空军产线"),
        NAVAL_AND_SUBMERSIBLE(5, "Naval & Submersible Line / 海军与潜航产线"),
        EXPERIMENTAL_AND_COMPOSITE(6, "Experimental & Composite / 实验与复合家族"),
    }

    data class ZoneSummary(
        val zone: Zone,
        val minX: Double,
        val maxX: Double,
        val minY: Double,
        val maxY: Double,
        val unitTypeIds: List<String>,
    ) {
        val centerX: Double get() = (minX + maxX) * 0.5
        val centerY: Double get() = (minY + maxY) * 0.5
    }

    data class BuiltGallery(
        val map: MapDefinition,
        val scenario: Scenario,
        val zones: List<ZoneSummary>,
        val exhibitedTypeIds: Set<String>,
        val columnAUnitIds: List<String>,
        val columnBUnitIds: List<String>,
        val columnCAttackerIds: List<String>,
        val columnCTargetIds: List<String>,
    )

    private enum class TargetDomain { LAND, WATER_SURFACE, AIR, UNDERWATER }

    private data class ExhibitedRow(
        val zone: Zone,
        val typeKey: String,
        val definition: UnitDefinition,
        val attachmentOverrides: Map<Int, String> = emptyMap(),
        val suffix: String = "",
        val pedestalOnly: Boolean = false,
    )

    internal fun biomeTileSets(): List<TileSetDefinition> = listOf(
        TileSetDefinition(
            firstGid = 1,
            name = "grass",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("bitmaps/longgrass.png"),
            blockedTileIds = emptySet(),
            tileCount = 1,
            columns = 1,
        ),
        TileSetDefinition(
            firstGid = 2,
            name = "sand",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("bitmaps/sand.png"),
            blockedTileIds = emptySet(),
            tileCount = 1,
            columns = 1,
        ),
        TileSetDefinition(
            firstGid = 3,
            name = "shallowwater",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("bitmaps/shallowwater.png"),
            blockedTileIds = emptySet(),
            hoverBlockedTileIds = emptySet(),
            overCliffBlockedTileIds = emptySet(),
            waterTileIds = setOf(0),
            tileCount = 1,
            columns = 1,
        ),
        TileSetDefinition(
            firstGid = 4,
            name = "deepwater",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("bitmaps/deepwater.png"),
            blockedTileIds = emptySet(),
            hoverBlockedTileIds = emptySet(),
            overCliffBlockedTileIds = emptySet(),
            waterTileIds = setOf(0),
            tileCount = 1,
            columns = 1,
        ),
        TileSetDefinition(
            firstGid = 5,
            name = "mountain",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("bitmaps/stone.png"),
            blockedTileIds = setOf(0),
            hoverBlockedTileIds = setOf(0),
            overCliffBlockedTileIds = setOf(0),
            tileCount = 1,
            columns = 1,
        ),
        TileSetDefinition(
            firstGid = 6,
            name = "dirt",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("bitmaps/dirt.png"),
            blockedTileIds = emptySet(),
            resourcePoolTileIds = setOf(0),
            tileCount = 1,
            columns = 1,
        ),
    )

    fun extractAuthenticPackDefinitions(definitions: Map<String, UnitDefinition>): Map<String, UnitDefinition> {
        val authentic = ScenarioCatalog.authenticPackDefinitions(definitions)
        val filtered = LinkedHashMap<String, UnitDefinition>()
        for ((id, def) in authentic) {
            if (id in SYNTHETIC_BENCHMARK_IDS) continue
            filtered[id] = def
        }
        return if (filtered.isNotEmpty()) filtered else LinkedHashMap(authentic)
    }

    fun classifyZone(def: UnitDefinition): Zone {
        if (def.building != null) return Zone.BUILDINGS
        if (def.transport == TransportProfile.NAUTILUS_SUBMERGED || NautilusRules.supports(def)) {
            return Zone.NAVAL_AND_SUBMERSIBLE
        }
        if (def.attachmentLayout != null || def.attachmentModule != null || def.blink != null ||
            (def.customActions != null && def.mech == null && def.afterburn == null) ||
            (def.movement.type != MovementType.AIR && def.movement.type != MovementType.WATER && def.radius >= 28.0)
        ) {
            return Zone.EXPERIMENTAL_AND_COMPOSITE
        }
        if (def.movement.type == MovementType.WATER ||
            SubmarineMotion.isSubmersible(def) || def.fixedUnderwaterTarget != null ||
            def.transport == TransportProfile.NATIVE_HOVERCRAFT ||
            (def.transport == TransportProfile.AUTHORED && def.movement.type == MovementType.HOVER &&
                def.transportSettings?.unloadTerrain == TransportUnloadTerrain.LAND)
        ) {
            return Zone.NAVAL_AND_SUBMERSIBLE
        }
        if (def.movement.type == MovementType.AIR) {
            return if (def.radius >= 34.0) Zone.EXPERIMENTAL_AND_COMPOSITE else Zone.AIR_FORCE
        }
        if (def.mech != null) return Zone.MECHS
        return Zone.LAND_VEHICLES
    }

    private fun nautilusSubgroupOrder(def: UnitDefinition): Int = when {
        def.transport != TransportProfile.NAUTILUS_SUBMERGED && !NautilusRules.supports(def) -> 0
        def.movement.type == MovementType.OVER_CLIFF_WATER -> 1 // Land form (extended legs)
        def.movement.type == MovementType.HOVER -> 2 // Surface form (retracted legs)
        else -> 3 // Submerged form (deep-sea tint, no shadow)
    }

    private fun hasExactSightValidationLock(def: UnitDefinition): Boolean =
        ExperimentalFactoryRules.supports(def) ||
            NautilusRules.supports(def) ||
            def.maintenance == MaintenanceProfile.SCOUT_BOT ||
            AaBeamGunship.supports(def) ||
            Bunker.supports(def) ||
            FactoryExit.supportsSeaFactory(def) ||
            FactoryExit.supportsAirFactory(def) ||
            FactoryExit.supportsMechFactory(def) ||
            MechEngineer.supports(def) ||
            def.transport == TransportProfile.NATIVE_DROPSHIP ||
            def.transport == TransportProfile.NATIVE_HOVERCRAFT ||
            def.pointDefense != null

    internal fun withGallerySightRange(def: UnitDefinition, minSightTiles: Int = 320): UnitDefinition {
        if (def.fogOfWarSightRange >= minSightTiles || hasExactSightValidationLock(def)) return def
        return UnitDefinition(
            id = def.id,
            className = def.className,
            radius = def.radius,
            displayRadius = def.displayRadius,
            totalFrames = def.totalFrames,
            imagePath = def.imagePath,
            imageScale = def.imageScale,
            movement = def.movement,
            retainedUnconsumed = def.retainedUnconsumed,
            fogOfWarSightRange = minSightTiles,
            combat = def.combat,
            durability = def.durability,
            building = def.building,
            production = def.production,
            build = def.build,
            directHitTargetKind = def.directHitTargetKind,
            pointDefense = def.pointDefense,
            upgrades = def.upgrades,
            income = def.income,
            builder = def.builder,
            construction = def.construction,
            deathExplosion = def.deathExplosion,
            mech = def.mech,
            rotor = def.rotor,
            fixedUnderwaterTarget = def.fixedUnderwaterTarget,
            authoredWaterCombat = def.authoredWaterCombat,
            shadowImagePath = def.shadowImagePath,
            shield = def.shield,
            shieldImagePath = def.shieldImagePath,
            submarine = def.submarine,
            amphibiousJet = def.amphibiousJet,
            transport = def.transport,
            transportSlots = def.transportSlots,
            transportSettings = def.transportSettings,
            energy = def.energy,
            customActions = def.customActions,
            afterburnTrailImagePath = def.afterburnTrailImagePath,
            groundHeight = def.groundHeight,
            maintenance = def.maintenance,
            reclaimPrice = def.reclaimPrice,
            selfRegenRate = def.selfRegenRate,
            techLevel = def.techLevel,
            nuclearSilo = def.nuclearSilo,
            attachmentLayout = def.attachmentLayout,
            attachmentModule = def.attachmentModule,
            afterburn = def.afterburn,
            blink = def.blink,
            attackMovement = def.attackMovement,
            initialWeaponFlagZero = def.initialWeaponFlagZero,
            authoredAirCombat = def.authoredAirCombat,
            authoredMaintenance = def.authoredMaintenance,
            movementCollision = if (def.explicitMovementCollision) def.movementCollision else null,
            mass = def.mass,
            explicitMovementCollision = def.explicitMovementCollision,
            overrideAndReplace = def.overrideAndReplace,
            aiHints = def.aiHints,
            deathSound = def.deathSound,
            displayText = def.displayText,
            displayTextZh = def.displayTextZh,
            displayDescription = def.displayDescription,
            displayDescriptionZh = def.displayDescriptionZh,
            isBio = def.isBio,
            showRangeUIGuide = def.showRangeUIGuide,
            arm1ImagePath = def.arm1ImagePath,
            arm2ImagePath = def.arm2ImagePath,
        )
    }

    fun buildDefaultMap(): MapDefinition {
        // Deterministic preview map when called without a specific content pack
        val minimal = TestContentPlaceholders.minimalDefinitions()
        return build(minimal).map
    }

    fun buildScenario(definitions: Map<String, UnitDefinition>): Scenario = build(definitions).scenario

    fun build(definitions: Map<String, UnitDefinition>): BuiltGallery {
        val rawPackDefs = extractAuthenticPackDefinitions(definitions)
        val packDefs = LinkedHashMap<String, UnitDefinition>(rawPackDefs.size).apply {
            for ((k, v) in rawPackDefs) put(k, withGallerySightRange(v))
        }
        val standaloneEntries = packDefs.entries.filter { it.value.attachmentModule == null }
        val standalone = standaloneEntries.map { it.value }
        val keyByDef = java.util.IdentityHashMap<UnitDefinition, String>().apply {
            for ((k, v) in packDefs) put(v, k)
        }
        val moduleEntries = packDefs.entries.filter { it.value.attachmentModule != null }.sortedBy { it.key }

        val byZone = Zone.entries.associateWith { mutableListOf<ExhibitedRow>() }
        for ((typeKey, def) in standaloneEntries.sortedWith(
            compareBy<Map.Entry<String, UnitDefinition>>(
                { classifyZone(it.value).index },
                { it.value.building == null },
                { nautilusSubgroupOrder(it.value) > 0 },
                { nautilusSubgroupOrder(it.value) },
                { it.value.foundationMovementType == MovementType.WATER },
                { it.value.techLevel },
                { it.value.radius },
                { it.key },
            )
        )) {
            val zone = classifyZone(def)
            val layout = def.attachmentLayout
            if (layout != null && moduleEntries.isNotEmpty()) {
                val nonEmpty = moduleEntries.filter { !checkNotNull(it.value.attachmentModule).empty }
                if (nonEmpty.isEmpty()) {
                    byZone.getValue(zone) += ExhibitedRow(zone, typeKey, def)
                } else {
                    val slotNums = layout.slots.map { it.number }
                    val chunks = nonEmpty.chunked(slotNums.size.coerceAtLeast(1))
                    chunks.forEachIndexed { cIdx, chunk ->
                        val mapOverrides = LinkedHashMap<Int, String>()
                        slotNums.forEachIndexed { sIdx, slotNum ->
                            val modEntry = chunk.getOrNull(sIdx) ?: chunk.last()
                            mapOverrides[slotNum] = modEntry.key
                        }
                        byZone.getValue(zone) += ExhibitedRow(zone, typeKey, def, mapOverrides, suffix = "loadout${cIdx + 1}")
                    }
                }
            } else {
                byZone.getValue(zone) += ExhibitedRow(zone, typeKey, def)
            }
        }
        for ((modKey, modDef) in moduleEntries) {
            byZone.getValue(Zone.EXPERIMENTAL_AND_COMPOSITE) += ExhibitedRow(
                zone = Zone.EXPERIMENTAL_AND_COMPOSITE,
                typeKey = modKey,
                definition = modDef,
                pedestalOnly = true,
            )
        }

        // Dynamic target dummy selection strictly from real pack definitions (zero hardcoded IDs)
        val landDummyDef = standalone
            .filter {
                it.building == null && it.attachmentLayout == null &&
                    it.movement.type in setOf(MovementType.LAND, MovementType.HOVER) &&
                    it.maximumHealth != null && it.fixedUnderwaterTarget == null &&
                    !SubmarineMotion.isSubmersible(it) && it.amphibiousJet == null
            }
            .minByOrNull { kotlin.math.abs(it.radius - 12.0) }
            ?: standalone.firstOrNull { it.maximumHealth != null }
            ?: standalone.first()

        val waterSurfaceDummyDef = standalone
            .filter {
                it.building == null && it.movement.type == MovementType.WATER &&
                    it.maximumHealth != null && it.fixedUnderwaterTarget == null &&
                    !SubmarineMotion.isSubmersible(it)
            }
            .minByOrNull { kotlin.math.abs(it.radius - 15.0) }
            ?: standalone.firstOrNull {
                it.building == null && it.movement.type == MovementType.HOVER && it.maximumHealth != null
            }
            ?: landDummyDef

        val airDummyDef = standalone
            .filter {
                it.building == null && it.movement.type == MovementType.AIR &&
                    it.maximumHealth != null && it.amphibiousJet == null &&
                    it.attackMovement != AttackMovementProfile.BOMBER
            }
            .minByOrNull { kotlin.math.abs(it.radius - 12.0) }
            ?: standalone.firstOrNull { it.movement.type == MovementType.AIR && it.maximumHealth != null }
            ?: landDummyDef

        val underwaterDummyDef = standalone
            .firstOrNull { it.fixedUnderwaterTarget != null && it.maximumHealth != null }
            ?: standalone.firstOrNull { SubmarineMotion.isSubmersible(it) && it.maximumHealth != null }
            ?: waterSurfaceDummyDef

        // Layout: 2 side-by-side grand halls (West Hall: Zones 1, 2, 3; East Hall: Zones 4, 5, 6)
        // Each hall is 64 tiles (1280px) wide so an entire hall's A/B/C triad fits comfortably inside 1920x1080!
        val hallWidthTiles = 66 // 1320px per hall
        val dividerTiles = 3
        val marginTiles = 3
        val totalWidthTiles = marginTiles * 2 + hallWidthTiles * 2 + dividerTiles // 141 tiles = 2820px

        fun rowHeightTiles(row: ExhibitedRow): Int {
            if (row.pedestalOnly) return 3 // compact 60px row for attachment pedestals
            val def = row.definition
            val boundR = max(def.radius, def.movementCollision.boundingRadius)
            val footprintPx = def.building?.footprint?.let { (it.bottom - it.top + 3) * 20.0 } ?: 0.0
            val turnRadiusPx = if (!def.movement.canTurnInPlace && def.movement.moveSpeed > 0.0 && def.movement.maxTurnSpeed > 0.0) {
                def.movement.moveSpeed / (def.movement.maxTurnSpeed * PI / 180.0)
            } else 0.0
            val neededPx = maxOf(footprintPx, boundR * 2.8 + 56.0, turnRadiusPx * 2.2 + boundR * 2.0 + 44.0)
            return ceil(neededPx / 20.0).toInt().coerceAtLeast(6)
        }

        val westZones = listOf(Zone.BUILDINGS, Zone.LAND_VEHICLES, Zone.MECHS)
        val eastZones = listOf(Zone.AIR_FORCE, Zone.NAVAL_AND_SUBMERSIBLE, Zone.EXPERIMENTAL_AND_COMPOSITE)

        fun hallHeightTiles(zones: List<Zone>): Int {
            var tiles = marginTiles + 2
            for (z in zones) {
                val rows = byZone.getValue(z)
                if (rows.isEmpty()) continue
                val regularRows = rows.filter { !it.pedestalOnly }
                val pedestals = rows.filter { it.pedestalOnly }
                tiles += 2 // zone header margin
                for (r in regularRows) tiles += rowHeightTiles(r)
                if (pedestals.isNotEmpty()) {
                    tiles += ceil(pedestals.size / 6.0).toInt() * 4 + 2
                }
                tiles += 2 // zone footer separator
            }
            return tiles + marginTiles
        }

        val totalHeightTiles = max(hallHeightTiles(westZones), hallHeightTiles(eastZones)).coerceAtLeast(48)
        val cellCount = totalWidthTiles * totalHeightTiles
        val groundGids = IntArray(cellCount) { 1 } // GID 1 = grass
        val landBlocked = BooleanArray(cellCount)
        val waterBlocked = BooleanArray(cellCount) { true }
        val hoverBlocked = BooleanArray(cellCount)
        val waterCells = BooleanArray(cellCount)
        val resourcePools = BooleanArray(cellCount)

        fun setTile(col: Int, row: Int, gid: Int, isWater: Boolean = false, isWall: Boolean = false, isPool: Boolean = false) {
            if (col !in 0 until totalWidthTiles || row !in 0 until totalHeightTiles) return
            val idx = row * totalWidthTiles + col
            groundGids[idx] = gid
            when {
                isWall -> {
                    landBlocked[idx] = true
                    waterBlocked[idx] = true
                    hoverBlocked[idx] = true
                    waterCells[idx] = false
                }
                isWater -> {
                    landBlocked[idx] = true
                    waterBlocked[idx] = false
                    hoverBlocked[idx] = false
                    waterCells[idx] = true
                }
                else -> {
                    landBlocked[idx] = false
                    waterBlocked[idx] = true
                    hoverBlocked[idx] = false
                    waterCells[idx] = false
                    if (isPool) resourcePools[idx] = true
                }
            }
        }

        // Outer stone border + central hall stone divider
        val centerDividerStartCol = marginTiles + hallWidthTiles
        for (r in 0 until totalHeightTiles) {
            for (c in 0 until totalWidthTiles) {
                val border = c < marginTiles - 1 || c >= totalWidthTiles - (marginTiles - 1) ||
                    r < marginTiles - 1 || r >= totalHeightTiles - (marginTiles - 1)
                val midWall = c in centerDividerStartCol until (centerDividerStartCol + dividerTiles)
                if (border || midWall) {
                    setTile(c, r, gid = 5, isWall = true)
                }
            }
        }

        val spawns = mutableListOf<UnitSpawn>()
        val zoneSummaries = mutableListOf<ZoneSummary>()
        val colAIds = mutableListOf<String>()
        val colBIds = mutableListOf<String>()
        val colCAttackerIds = mutableListOf<String>()
        val colCTargetIds = mutableListOf<String>()
        var spawnSeq = 0
        fun nextId(prefix: String): String {
            spawnSeq += 1
            return String.format("%s-%03d", prefix, spawnSeq)
        }

        fun paintRect(c0: Int, r0: Int, c1: Int, r1: Int, gid: Int, isWater: Boolean = false, isWall: Boolean = false) {
            for (r in r0..r1) for (c in c0..c1) setTile(c, r, gid = gid, isWater = isWater, isWall = isWall)
        }

        fun layoutHall(zones: List<Zone>, hallStartCol: Int) {
            var cursorRow = marginTiles + 1
            val hallEndCol = hallStartCol + hallWidthTiles - 1
            val hallBaseX = hallStartCol * 20.0

            for (zone in zones) {
                val rows = byZone.getValue(zone)
                if (rows.isEmpty()) continue
                val zoneStartRow = cursorRow
                // Sand header strip separating zones visually
                paintRect(hallStartCol, cursorRow, hallEndCol, cursorRow, gid = 2)
                cursorRow += 2

                val regularRows = rows.filter { !it.pedestalOnly }
                val pedestalRows = rows.filter { it.pedestalOnly }

                for (row in regularRows) {
                    val def = row.definition
                    val hTiles = rowHeightTiles(row)
                    val rowStartTile = cursorRow
                    val rowEndTile = cursorRow + hTiles - 1
                    val centerY = ((rowStartTile + rowEndTile + 1) * 0.5) * 20.0

                    val waterUnit = def.movement.type == MovementType.WATER ||
                        def.foundationMovementType == MovementType.WATER ||
                        def.production?.exitProfile == FactoryExitProfile.NATIVE_SEA ||
                        def.fixedUnderwaterTarget != null ||
                        SubmarineMotion.isSubmersible(def) ||
                        def.transport == TransportProfile.NATIVE_HOVERCRAFT ||
                        (def.transport == TransportProfile.NAUTILUS_SUBMERGED && def.movement.type != MovementType.OVER_CLIFF_WATER)
                    val hasAmphibiousSubPose = def.amphibiousJet != null

                    if (waterUnit) {
                        paintRect(hallStartCol, rowStartTile, hallEndCol, rowEndTile, gid = 4, isWater = true)
                    } else {
                        paintRect(hallStartCol, rowStartTile, hallEndCol, rowEndTile, gid = 1, isWater = false)
                        // Subtle sand lane markers between Col A / Col B / Col C
                        paintRect(hallStartCol + 12, rowStartTile, hallStartCol + 12, rowEndTile, gid = 2)
                        paintRect(hallStartCol + 34, rowStartTile, hallStartCol + 34, rowEndTile, gid = 2)
                        if (hasAmphibiousSubPose) {
                            // Dedicated deep-water pocket in Column A for amphibiousJet submerged pose
                            paintRect(hallStartCol + 7, rowStartTile + 1, hallStartCol + 11, rowEndTile - 1, gid = 4, isWater = true)
                        }
                    }

                    val rowTypeKey = row.typeKey
                    val tag = if (row.suffix.isEmpty()) rowTypeKey else "${rowTypeKey}_${row.suffix}"

                    // --- Column A: Static Exhibition ---
                    if (def.building != null) {
                        val rawPos = Position(hallBaseX + 140.0, centerY)
                        val snapped = ConstructionPlacement.snap(rawPos, def.building.anchor)
                        if (def.building.requiresResourcePool) {
                            val poolCol = MapBounds.cell(snapped.x, 20, totalWidthTiles)
                            val poolRow = MapBounds.cell(snapped.y, 20, totalHeightTiles)
                            setTile(poolCol, poolRow, gid = 6, isWater = false, isPool = true)
                        }
                        val idA = nextId("gal-a-$tag")
                        spawns += UnitSpawn(
                            unitId = idA,
                            ownerPlayerId = "p1",
                            typeId = rowTypeKey,
                            position = snapped,
                            heading = 90.0,
                            pacifistShowcase = true,
                            exhibitionKeepAlive = true,
                        )
                        colAIds += idA
                    } else if (SubmarineMotion.isSubmersible(def)) {
                        val idSurf = nextId("gal-a-surf-$tag")
                        spawns += UnitSpawn(
                            unitId = idSurf,
                            ownerPlayerId = "p1",
                            typeId = rowTypeKey,
                            position = Position(hallBaseX + 95.0, centerY),
                            heading = 90.0,
                            initialSubmarineSurfaced = true,
                            pacifistShowcase = true,
                            exhibitionHoldPosition = true,
                            exhibitionKeepAlive = true,
                        )
                        colAIds += idSurf
                        val idSub = nextId("gal-a-sub-$tag")
                        spawns += UnitSpawn(
                            unitId = idSub,
                            ownerPlayerId = "p1",
                            typeId = rowTypeKey,
                            position = Position(hallBaseX + 185.0, centerY),
                            heading = 90.0,
                            initialSubmarineSurfaced = false,
                            pacifistShowcase = true,
                            exhibitionHoldPosition = true,
                            exhibitionKeepAlive = true,
                        )
                        colAIds += idSub
                    } else if (def.amphibiousJet != null) {
                        val idAir = nextId("gal-a-air-$tag")
                        spawns += UnitSpawn(
                            unitId = idAir,
                            ownerPlayerId = "p1",
                            typeId = rowTypeKey,
                            position = Position(hallBaseX + 90.0, centerY),
                            heading = 90.0,
                            initialSubmarineSurfaced = true,
                            pacifistShowcase = true,
                            exhibitionHoldPosition = true,
                            exhibitionKeepAlive = true,
                        )
                        colAIds += idAir
                        val idSub = nextId("gal-a-sub-$tag")
                        spawns += UnitSpawn(
                            unitId = idSub,
                            ownerPlayerId = "p1",
                            typeId = rowTypeKey,
                            position = Position(hallBaseX + 185.0, centerY),
                            heading = 90.0,
                            initialSubmarineSurfaced = false,
                            pacifistShowcase = true,
                            exhibitionHoldPosition = true,
                            exhibitionKeepAlive = true,
                        )
                        colAIds += idSub
                    } else {
                        val isSubmergedNautilus = NautilusRules.supports(def) && def.movement.type == MovementType.WATER &&
                            def.transport == TransportProfile.NAUTILUS_SUBMERGED && def.customActions?.actions?.any {
                                it.name.contains("surface", ignoreCase = true)
                            } == true
                        val idA = nextId("gal-a-$tag")
                        spawns += UnitSpawn(
                            unitId = idA,
                            ownerPlayerId = "p1",
                            typeId = rowTypeKey,
                            position = Position(hallBaseX + 130.0, centerY),
                            heading = 90.0,
                            initialSubmarineSurfaced = if (isSubmergedNautilus) false else null,
                            initialAttachmentOverrides = row.attachmentOverrides,
                            pacifistShowcase = true,
                            exhibitionHoldPosition = true,
                            exhibitionKeepAlive = true,
                        )
                        colAIds += idA
                    }

                    // --- Column B: Continuous Back-and-Forth Patrol ---
                    val isPatrollable = def.building == null &&
                        def.movement.type != MovementType.NONE &&
                        def.movement.moveSpeed > 0.0 &&
                        def.fixedUnderwaterTarget == null
                    if (isPatrollable) {
                        val wpLeft = Position(hallBaseX + 330.0, centerY)
                        val wpRight = Position(hallBaseX + 590.0, centerY)
                        val idB = nextId("gal-b-$tag")
                        spawns += UnitSpawn(
                            unitId = idB,
                            ownerPlayerId = "p1",
                            typeId = rowTypeKey,
                            position = wpLeft,
                            heading = 90.0,
                            initialPatrolWaypoints = listOf(wpRight, wpLeft),
                            initialAttachmentOverrides = row.attachmentOverrides,
                            pacifistShowcase = true,
                            exhibitionKeepAlive = true,
                        )
                        colBIds += idB
                    }

                    // --- Column C: Immortal-Target Live Fire ---
                    val effectiveCombatDef = if (row.attachmentOverrides.isNotEmpty()) {
                        row.attachmentOverrides.values.mapNotNull { packDefs[it] }.firstOrNull { hasShootableWeapon(it) }
                    } else {
                        def.takeIf { hasShootableWeapon(it) }
                    }
                    if (effectiveCombatDef != null && landDummyDef.maximumHealth != null) {
                        val domain = chooseTargetDomain(effectiveCombatDef, waterUnit)
                        val dummyDef = when (domain) {
                            TargetDomain.AIR -> airDummyDef
                            TargetDomain.UNDERWATER -> underwaterDummyDef
                            TargetDomain.WATER_SURFACE -> waterSurfaceDummyDef
                            TargetDomain.LAND -> landDummyDef
                        }
                        val minR = effectiveMinRange(effectiveCombatDef, domain)
                        val maxR = effectiveMaxRange(effectiveCombatDef, domain)
                        val shooterX = hallBaseX + 780.0
                        val lo = (minR + 48.0).coerceAtMost((maxR - 12.0).coerceAtLeast(24.0)).coerceAtLeast(24.0)
                        val hi = maxOf(lo, minOf((maxR - 16.0).coerceAtLeast(lo), 380.0))
                        val engageDist = ((minR + maxR) * 0.55).coerceIn(lo, hi)
                        val targetX = (shooterX + engageDist).coerceAtMost(hallBaseX + hallWidthTiles * 20.0 - 70.0)
                        val targetOffsetY = if (canRotateTurretFreely(effectiveCombatDef) && hTiles >= 6) -16.0 else 0.0
                        val targetPos = Position(targetX, centerY + targetOffsetY)

                        // Ensure target terrain matches dummy movement domain
                        val tCol = MapBounds.cell(targetPos.x, 20, totalWidthTiles)
                        val tRow = MapBounds.cell(targetPos.y, 20, totalHeightTiles)
                        if (domain == TargetDomain.WATER_SURFACE || domain == TargetDomain.UNDERWATER) {
                            paintRect((tCol - 2).coerceAtLeast(hallStartCol + 36), (tRow - 1).coerceAtLeast(rowStartTile),
                                (tCol + 2).coerceAtMost(hallEndCol), (tRow + 1).coerceAtMost(rowEndTile), gid = 4, isWater = true)
                        } else if (domain == TargetDomain.LAND && waterUnit) {
                            paintRect((tCol - 2).coerceAtLeast(hallStartCol + 36), (tRow - 1).coerceAtLeast(rowStartTile),
                                (tCol + 2).coerceAtMost(hallEndCol), (tRow + 1).coerceAtMost(rowEndTile), gid = 2, isWater = false)
                        }

                        val targetId = nextId("gal-target-$tag")
                        val dummyTypeKey = keyByDef[dummyDef] ?: dummyDef.id
                        spawns += UnitSpawn(
                            unitId = targetId,
                            ownerPlayerId = "p2",
                            typeId = dummyTypeKey,
                            position = targetPos,
                            heading = 270.0,
                            height = if (dummyDef.fixedUnderwaterTarget != null) dummyDef.fixedUnderwaterTarget.height else 0.0,
                            initialSubmarineSurfaced = when {
                                domain == TargetDomain.UNDERWATER && dummyDef.fixedUnderwaterTarget == null -> false
                                domain == TargetDomain.WATER_SURFACE && SubmarineMotion.isSubmersible(dummyDef) -> true
                                else -> null
                            },
                            immortalTarget = true,
                            pacifistShowcase = true,
                            exhibitionHoldPosition = true,
                            exhibitionKeepAlive = true,
                        )
                        colCTargetIds += targetId

                        val isBomber = def.attackMovement == AttackMovementProfile.BOMBER
                        val shooterPos = if (def.building != null) {
                            val snappedShooter = ConstructionPlacement.snap(Position(shooterX, centerY), def.building.anchor)
                            if (def.building.requiresResourcePool) {
                                val pc = MapBounds.cell(snappedShooter.x, 20, totalWidthTiles)
                                val pr = MapBounds.cell(snappedShooter.y, 20, totalHeightTiles)
                                setTile(pc, pr, gid = 6, isWater = false, isPool = true)
                            }
                            snappedShooter
                        } else {
                            Position(shooterX, centerY)
                        }
                        val shooterId = nextId("gal-c-$tag")
                        spawns += UnitSpawn(
                            unitId = shooterId,
                            ownerPlayerId = "p1",
                            typeId = rowTypeKey,
                            position = shooterPos,
                            heading = 90.0,
                            initialAttackTargetId = targetId,
                            initialAttachmentOverrides = row.attachmentOverrides,
                            exhibitionHoldPosition = !isBomber && def.building == null,
                            exhibitionKeepAlive = true,
                        )
                        colCAttackerIds += shooterId
                    }

                    cursorRow += hTiles
                }

                // Pedestal museum grid for attachment modules (ensures 100% pack typeId visual & loader coverage)
                if (pedestalRows.isNotEmpty()) {
                    val gridRows = ceil(pedestalRows.size / 6.0).toInt()
                    val startR = cursorRow
                    val endR = cursorRow + gridRows * 4 + 1
                    paintRect(hallStartCol, startR, hallEndCol, endR, gid = 2, isWater = false)
                    pedestalRows.forEachIndexed { idx, pRow ->
                        val gx = idx % 6
                        val gy = idx / 6
                        val px = hallBaseX + 110.0 + gx * 120.0
                        val py = (startR + 2 + gy * 4) * 20.0
                        val pid = nextId("gal-ped-${pRow.typeKey}")
                        spawns += UnitSpawn(
                            unitId = pid,
                            ownerPlayerId = "p1",
                            typeId = pRow.typeKey,
                            position = Position(px, py),
                            heading = 90.0,
                            exhibitionPedestal = true,
                            pacifistShowcase = true,
                            exhibitionHoldPosition = true,
                            exhibitionKeepAlive = true,
                        )
                        colAIds += pid
                    }
                    cursorRow = endR + 1
                }

                // Zone footer stone trim
                paintRect(hallStartCol, cursorRow, hallEndCol, cursorRow, gid = 2)
                val zoneEndRow = cursorRow
                cursorRow += 2

                zoneSummaries += ZoneSummary(
                    zone = zone,
                    minX = hallBaseX,
                    maxX = (hallEndCol + 1) * 20.0,
                    minY = zoneStartRow * 20.0,
                    maxY = (zoneEndRow + 1) * 20.0,
                    unitTypeIds = rows.map { it.typeKey }.distinct(),
                )
            }
        }

        layoutHall(westZones, marginTiles)
        layoutHall(eastZones, centerDividerStartCol + dividerTiles)

        val hoverGrid = BlockingGrid(totalWidthTiles, totalHeightTiles, hoverBlocked)
        val map = MapDefinition(
            widthTiles = totalWidthTiles,
            heightTiles = totalHeightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = biomeTileSets(),
            groundGids = groundGids,
            blocking = BlockingGrid(totalWidthTiles, totalHeightTiles, landBlocked),
            visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, groundGids)),
            waterBlockingOverride = BlockingGrid(totalWidthTiles, totalHeightTiles, waterBlocked),
            hoverBlockingOverride = hoverGrid,
            overCliffBlockingOverride = hoverGrid,
            overCliffWaterBlockingOverride = hoverGrid,
            resourcePoolsOverride = resourcePools,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
        )

        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "exhibition"),
            Player("p2", PlayerControl.NONE, "targets"),
        )

        val scenario = Scenario(
            scenarioId = SCENE_ID,
            map = map,
            unitDefinitions = packDefs,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            economyContract = EconomyContract(players.associate { it.playerId to 100_000L }),
            maintenanceContract = null,
            combatContract = CombatContract(
                worldSeed = ScenarioCatalog.DEFAULT_WORLD_SEED.toInt(),
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, u -> u.unitId to (8L + idx) }.toMap(),
                nextObjectId = 8L + spawns.size,
            ),
        )

        return BuiltGallery(
            map = map,
            scenario = scenario,
            zones = zoneSummaries.sortedBy { it.zone.index },
            exhibitedTypeIds = spawns.mapTo(linkedSetOf()) { it.typeId },
            columnAUnitIds = colAIds,
            columnBUnitIds = colBIds,
            columnCAttackerIds = colCAttackerIds,
            columnCTargetIds = colCTargetIds,
        )
    }

    internal fun hasShootableWeapon(def: UnitDefinition): Boolean {
        val combat = def.combat ?: return false
        val named = combat.namedWeapons?.ordered
        if (!named.isNullOrEmpty()) {
            return named.any { it.canShoot && it.interception == null }
        }
        return combat.attackRange > 0.0 && (combat.projectile.directDamage > 0.0 ||
            combat.projectile.ground != null || combat.projectile.splash != null ||
            combat.projectile.beam != null || combat.projectile.lightning)
    }

    private fun matchingWeapons(combat: CombatProfile, domain: TargetDomain) =
        combat.namedWeapons?.ordered?.filter { it.canShoot && it.interception == null }?.let { namedShootable ->
            val domainFiltered = namedShootable.filter { w ->
                when (domain) {
                    TargetDomain.AIR -> w.canAttackFlyingUnits
                    TargetDomain.UNDERWATER -> w.canAttackUnderwaterUnits
                    TargetDomain.LAND, TargetDomain.WATER_SURFACE -> w.canAttackLandUnits
                }
            }
            domainFiltered.ifEmpty { namedShootable }
        }.orEmpty()

    private fun effectiveMaxRange(def: UnitDefinition, domain: TargetDomain): Double {
        val combat = checkNotNull(def.combat)
        val matched = matchingWeapons(combat, domain)
        if (matched.isNotEmpty()) {
            return matched.maxOf { it.maximumRange ?: combat.attackRange }
        }
        return combat.attackRange
    }

    private fun effectiveMinRange(def: UnitDefinition, domain: TargetDomain): Double {
        val combat = checkNotNull(def.combat)
        val matched = matchingWeapons(combat, domain)
        if (matched.isNotEmpty()) {
            return matched.minOf { it.minimumRange }
        }
        return 0.0
    }

    private fun canRotateTurretFreely(def: UnitDefinition): Boolean {
        val combat = def.combat ?: return false
        val namedShootable = combat.namedWeapons?.ordered?.filter { it.canShoot && it.interception == null }.orEmpty()
        if (namedShootable.isNotEmpty()) {
            return namedShootable.any { (it.limitingAngle == null || it.limitingAngle >= 45.0) && it.turnSpeed > 0.0 }
        }
        return combat.turretTurnSpeed > 0.0
    }

    private fun chooseTargetDomain(def: UnitDefinition, shooterOnWater: Boolean): TargetDomain {
        if (def.maintenance == MaintenanceProfile.MECH_ENGINEER) return TargetDomain.AIR
        if (def.afterburn != null && def.combat?.projectile?.beam != null) return TargetDomain.AIR
        val combat = checkNotNull(def.combat)
        val namedShootable = combat.namedWeapons?.ordered?.filter { it.canShoot && it.interception == null }.orEmpty()
        if (namedShootable.isEmpty()) {
            return if (shooterOnWater) TargetDomain.WATER_SURFACE else TargetDomain.LAND
        }
        val canLand = namedShootable.any { it.canAttackLandUnits }
        val canAir = namedShootable.any { it.canAttackFlyingUnits }
        val canUnder = namedShootable.any { it.canAttackUnderwaterUnits }
        return when {
            canAir && !canLand && !canUnder -> TargetDomain.AIR
            canUnder && !canLand && !canAir -> TargetDomain.UNDERWATER
            canLand && shooterOnWater -> TargetDomain.WATER_SURFACE
            canLand -> TargetDomain.LAND
            canAir -> TargetDomain.AIR
            canUnder -> TargetDomain.UNDERWATER
            else -> if (shooterOnWater) TargetDomain.WATER_SURFACE else TargetDomain.LAND
        }
    }
}

private object TestContentPlaceholders {
    fun minimalDefinitions(): Map<String, UnitDefinition> {
        val dummy = UnitDefinition(
            id = "c_tank",
            className = "CustomUnitMetadata",
            radius = 11.0,
            displayRadius = 11.0,
            totalFrames = 1,
            imagePath = Paths.get("tank.png"),
            imageScale = 1.0,
            movement = MovementProfile(MovementType.LAND, 1.1, 0.07, 0.12, 4.1, 0.25, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 18,
            durability = DurabilityProfile(210.0, null),
        )
        return mapOf("c_tank" to dummy)
    }
}
