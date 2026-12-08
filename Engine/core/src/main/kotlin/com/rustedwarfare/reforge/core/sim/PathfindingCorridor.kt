package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Single-map 7-station *Pathfinding Corridor* (`寻路回廊`, ENG-P020-006 / SPEC §4.5):
 *
 * Partitions one `128 × 98` multi-biome showcase map (`2,560 × 1,960` world units) with impassable
 * stone dividers into **7 isolated, zero-interference navigation & capsule-kinematics stations**:
 * - **Station 1 (多门拥堵分流)**: 3 unequal-width gates (`1-tile`, `3-tile`, `5-tile`) + 32-tank crowd dynamic queue splitting;
 * - **Station 2 (窄桥对向错车)**: 1-tile single-lane bridge over deepwater river, opposed crossing & mouth yielding;
 * - **Station 3 (混编超车与向心收拢)**: Fast scouts + hover tanks overtaking slow heavies inside a 12-tile corridor + seedless centripetal settling;
 * - **Station 4 (死胡同饱和外溢)**: Undersized `8 × 4` single-mouth cul-de-sac pocket + 100-tank deepest-first fill & outward overflow settling;
 * - **Station 5 (`Alt` 编队护航)**: Fast fragile ranged escorts starting ahead of slow heavy vanguards under explicit `Alt` (`cohortEscort = true`) canyon pacing & reconvergence;
 * - **Station 6 (连续出厂扇形散开与并线)**: Land factory no-rally continuous radial fan-out + Mech factory `setRally` non-braking merge + Sea factory coastal harbor parallel berthing;
 * - **Station 7 (复杂海湾与修长单位试航区)**: Slender `84 × 20` fleet parallel lanes, S-channel + `180°` U-bend funnel & $R_{\min}$ arc filleting, 4-stage `linearThrottle` north-aligned parallel berthing, narrow-cove reactive K-Turn, mass-ratio rotational/hull sweep push of light boats, and submarine buoyant surfacing push beneath a packed surface group.
 *
 * **Dual Interactive & Automated Tour Modes**:
 * - Entering normally from "测试与沙盒" calls [buildScenario] without [issueOrders]: **100% of units across all 7 stations stand neatly in `Idle` formation** (`pacifistShowcase = true`, zero patrol auto-motion, zero cross-fire, 100% map illumination) ready for free player box-selection & sandbox play.
 * - Automated tour / benchmark mode invokes [issueOrders] (or live client input choreography), activating all 7 stations simultaneously or sequentially and verifying [assertOutcome] with `0` `> 2s` stalls.
 */
object PathfindingCorridor {
    const val SCENE_ID: String = "pathfinding-corridor"
    const val WIDTH_TILES: Int = 128
    const val HEIGHT_TILES: Int = 98
    const val DEFAULT_STEPS: Int = 2900
    const val S1_CROWD_COUNT: Int = 32

    val GATES: List<DiagnosticGateLine> = listOf(
        // Station 1: 3 unequal-width gates at col 36 (x = 720..740): 1-tile (row 7), 3-tile (rows 10..12), 5-tile (rows 15..19)
        DiagnosticGateLine("s1-gate-1tile", axisX = true, entryThreshold = 720.0, exitThreshold = 744.0, minOrtho = 138.0, maxOrtho = 162.0, positiveDirection = true),
        DiagnosticGateLine("s1-gate-3tile", axisX = true, entryThreshold = 720.0, exitThreshold = 744.0, minOrtho = 198.0, maxOrtho = 262.0, positiveDirection = true),
        DiagnosticGateLine("s1-gate-5tile", axisX = true, entryThreshold = 720.0, exitThreshold = 744.0, minOrtho = 298.0, maxOrtho = 402.0, positiveDirection = true),
        // Station 2: 1-tile bridge exits at cols 98..102 (x = 1960..2060, row 10 y = 200..220)
        DiagnosticGateLine("s2-bridge-east-exit", axisX = true, entryThreshold = 2025.0, exitThreshold = 2065.0, minOrtho = 195.0, maxOrtho = 225.0, positiveDirection = true),
        DiagnosticGateLine("s2-bridge-west-exit", axisX = true, entryThreshold = 1995.0, exitThreshold = 1955.0, minOrtho = 195.0, maxOrtho = 225.0, positiveDirection = false),
        // Station 3: Corridor overtake midline at x = 640
        DiagnosticGateLine("s3-overtake-x640", axisX = true, entryThreshold = 600.0, exitThreshold = 640.0, minOrtho = 515.0, maxOrtho = 765.0, positiveDirection = true),
        // Station 4: Cul-de-sac pocket mouth at col 106 (x = 2120, rows 30..33 y = 600..680)
        DiagnosticGateLine("s4-pocket-mouth-x2120", axisX = true, entryThreshold = 2080.0, exitThreshold = 2125.0, minOrtho = 595.0, maxOrtho = 685.0, positiveDirection = true),
        // Station 5: Canyon escort exit at col 35 (x = 700, rows 47..59 y = 940..1200)
        DiagnosticGateLine("s5-canyon-exit-x700", axisX = true, entryThreshold = 660.0, exitThreshold = 705.0, minOrtho = 935.0, maxOrtho = 1205.0, positiveDirection = true),
    )

    fun buildMap(): MapDefinition {
        val w = WIDTH_TILES
        val h = HEIGHT_TILES
        val total = w * h
        val groundGids = IntArray(total) { 1 } // default grass
        val landBlocked = BooleanArray(total) { false }
        val waterBlocked = BooleanArray(total) { true }
        val hoverBlocked = BooleanArray(total) { false }
        val waterCells = BooleanArray(total) { false }

        fun setWall(c: Int, r: Int) {
            if (c !in 0 until w || r !in 0 until h) return
            val i = r * w + c
            groundGids[i] = 5
            landBlocked[i] = true
            waterBlocked[i] = true
            hoverBlocked[i] = true
            waterCells[i] = false
        }

        fun setLand(c: Int, r: Int, sand: Boolean = false) {
            if (c !in 0 until w || r !in 0 until h) return
            val i = r * w + c
            groundGids[i] = if (sand) 2 else 1
            landBlocked[i] = false
            waterBlocked[i] = true
            hoverBlocked[i] = false
            waterCells[i] = false
        }

        fun setWater(c: Int, r: Int, shallow: Boolean = false) {
            if (c !in 0 until w || r !in 0 until h) return
            val i = r * w + c
            groundGids[i] = if (shallow) 3 else 4
            landBlocked[i] = true
            waterBlocked[i] = false
            hoverBlocked[i] = false
            waterCells[i] = true
        }

        fun wallRect(c0: Int, r0: Int, c1: Int, r1: Int) {
            for (r in r0..r1) for (c in c0..c1) setWall(c, r)
        }

        fun landRect(c0: Int, r0: Int, c1: Int, r1: Int, sand: Boolean = false) {
            for (r in r0..r1) for (c in c0..c1) setLand(c, r, sand)
        }

        fun waterRect(c0: Int, r0: Int, c1: Int, r1: Int, shallow: Boolean = false) {
            for (r in r0..r1) for (c in c0..c1) setWater(c, r, shallow)
        }

        // Outer stone boundary walls
        wallRect(0, 0, w - 1, 0)
        wallRect(0, h - 1, w - 1, h - 1)
        wallRect(0, 0, 0, h - 1)
        wallRect(w - 1, 0, w - 1, h - 1)

        // Horizontal stone dividers isolating the 4 vertical bands
        wallRect(1, 21, w - 2, 21)
        wallRect(1, 42, w - 2, 42)
        wallRect(1, 65, w - 2, 65)

        // Vertical stone dividers inside Bands 1..3
        wallRect(75, 1, 75, 20)
        wallRect(63, 22, 63, 41)
        wallRect(63, 43, 63, 64)

        // =========================================================================
        // Station 1 (cols 1..74, rows 1..20): 3 Unequal-Width Gates & Crowd Split
        // =========================================================================
        landRect(1, 1, 74, 20, sand = false)
        wallRect(36, 1, 36, 20)
        // Carve 1-tile narrow gate (row 7), 3-tile medium gate (rows 10..12), 5-tile wide gate (rows 15..19)
        landRect(34, 7, 39, 7, sand = true)
        landRect(34, 10, 39, 12, sand = true)
        landRect(34, 15, 39, 19, sand = true)

        // =========================================================================
        // Station 2 (cols 76..126, rows 1..20): 1-Tile Narrow Bridge Opposed Yield
        // =========================================================================
        landRect(76, 1, 126, 20, sand = false)
        waterRect(99, 1, 101, 20, shallow = false)
        waterRect(98, 1, 98, 20, shallow = true)
        waterRect(102, 1, 102, 20, shallow = true)
        // Impassable 5-tile river (cols 98..102) except the true 1-tile sand bridge at row 10
        landRect(96, 10, 104, 10, sand = true)

        // =========================================================================
        // Station 3 (cols 1..62, rows 22..41): Mixed Overtake & Centripetal Settle
        // =========================================================================
        wallRect(1, 22, 62, 25)
        wallRect(1, 38, 62, 41)
        landRect(1, 26, 62, 37, sand = false)
        landRect(4, 31, 56, 32, sand = true)

        // =========================================================================
        // Station 4 (cols 64..126, rows 22..41): Cul-de-Sac 100-Unit Overflow
        // =========================================================================
        landRect(64, 22, 126, 41, sand = false)
        // Undersized 8x4 single-mouth pocket at cols 106..113, rows 30..33 (mouth at col 106)
        wallRect(106, 22, 126, 29)
        wallRect(106, 34, 126, 41)
        wallRect(114, 30, 126, 33)
        landRect(106, 30, 113, 33, sand = true)

        // =========================================================================
        // Station 5 (cols 1..62, rows 43..64): Heavy Vanguard Alt Escort Canyon
        // =========================================================================
        landRect(1, 43, 62, 64, sand = false)
        // Central canyon cliffs at cols 26..34 leaving a 13-tile canyon pass (rows 47..59)
        wallRect(26, 43, 34, 46)
        wallRect(26, 60, 34, 64)
        landRect(6, 52, 58, 54, sand = true)

        // =========================================================================
        // Station 6 (cols 64..126, rows 43..64): Land / Mech / Sea Continuous Exit
        // =========================================================================
        // Three full-height (22-tile = 440px) side-by-side factory bays:
        // Bay 6A (cols 64..83): Land Factory No-Rally Radial Fan-Out (exits south)
        landRect(64, 43, 83, 64, sand = false)
        wallRect(84, 43, 84, 64)
        // Bay 6B (cols 85..104): Mech Factory Continuous Rally Merge (CUSTOM_MECH exits NORTH!)
        landRect(85, 43, 104, 64, sand = false)
        landRect(92, 45, 97, 48, sand = true) // North Mech rally pad highlight
        wallRect(105, 43, 105, 64)
        // Bay 6C (cols 106..126): Wide 420px Coastal Sea Factory Harbor Parallel Berthing
        landRect(106, 43, 126, 44, sand = true)
        waterRect(106, 45, 126, 64, shallow = false)

        // =========================================================================
        // Station 7 (cols 1..126, rows 66..96): Complex Bay & Slender Unit Trial Zone
        // =========================================================================
        waterRect(1, 66, 126, 96, shallow = false)
        // Partition Station 7 into 3 non-interfering maritime sub-basins:
        // Sub-basin 7A (cols 1..23): West Cliff Dock Reactive Short-Reverse K-Turn
        wallRect(24, 66, 24, 96)
        wallRect(1, 66, 4, 96)
        wallRect(5, 66, 9, 75)
        wallRect(5, 83, 9, 96)

        // Sub-basin 7B & 7C (cols 25..56): Rotational Sweep Push of Light Craft (north) + Submarine Surfacing Push (south)
        wallRect(57, 66, 57, 96)

        // Sub-basin 7D (cols 58..126, rows 66..88): Fleet Parallel Lanes + S-Channel + 180-deg U-Bend Funnel + North Anchorage
        wallRect(58, 89, 126, 96)
        wallRect(123, 66, 126, 88)
        // Reef 1 from north wall (cols 83..84, rows 66..74) -> leaves 14-tile south pass (rows 75..88)
        wallRect(83, 66, 84, 74)
        // Reef 2 from south wall (cols 97..98, rows 78..88) -> leaves 12-tile north pass (rows 66..77)
        wallRect(97, 78, 98, 88)
        // Reef 3: 180-degree U-bend peninsula from north wall (cols 111..112, rows 66..75) -> ships round rows 76..88 into North Anchorage (cols 113..122, rows 66..75)
        wallRect(111, 66, 112, 75)

        val hoverGrid = BlockingGrid(w, h, hoverBlocked)
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = UnitExhibitionGallery.biomeTileSets(),
            groundGids = groundGids,
            blocking = BlockingGrid(w, h, landBlocked),
            visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, groundGids)),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = hoverGrid,
            overCliffBlockingOverride = hoverGrid,
            overCliffWaterBlockingOverride = hoverGrid,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
        )
    }

    fun buildScenario(definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildMap()
        val rawPack = ScenarioCatalog.authenticPackDefinitions(definitions)
        val tunedDefs = LinkedHashMap<String, UnitDefinition>()
        for ((k, v) in definitions) {
            tunedDefs[k] = UnitExhibitionGallery.withGallerySightRange(v, minSightTiles = 320)
        }

        val baseTank = tunedDefs["c_tank"] ?: tunedDefs.values.first { it.building == null && it.movement.type == MovementType.LAND }

        // Tune c_tank with crisp build rate & full-map showcase vision
        tunedDefs["c_tank"] = UnitDefinition(
            id = "c_tank",
            className = baseTank.className,
            radius = 6.0,
            displayRadius = 6.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(
                type = MovementType.LAND,
                moveSpeed = 1.10,
                moveAccelerationSpeed = 0.08,
                moveDecelerationSpeed = 0.12,
                maxTurnSpeed = 4.5,
                turnAcceleration = 0.35,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 320,
            combat = baseTank.combat,
            durability = baseTank.durability ?: DurabilityProfile(210.0, null),
            build = BuildProfile(200L, 0.0045f),
            movementCollision = MovementCollisionShape.Circle(6.0),
            mass = 3_000.0,
        )

        // Tune fast_scout & slow_heavy so they serve BOTH Station 3 (overtake) AND Station 5 (Alt vanguard escort)
        // while staying 100% compatible with SandboxLoader.catalogVisualAliases!
        tunedDefs["fast_scout"] = UnitDefinition(
            id = "fast_scout",
            className = baseTank.className,
            radius = 6.0,
            displayRadius = 6.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(
                type = MovementType.LAND,
                moveSpeed = 1.65,
                moveAccelerationSpeed = 0.10,
                moveDecelerationSpeed = 0.16,
                maxTurnSpeed = 7.5,
                turnAcceleration = 1.0,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 320,
            combat = baseTank.combat?.copy(maxHp = 95.0, attackRange = 210.0),
            durability = DurabilityProfile(95.0, null),
            build = BuildProfile(180L, 0.015f),
            movementCollision = MovementCollisionShape.Circle(6.0),
            mass = 2_200.0,
        )

        tunedDefs["slow_heavy"] = UnitDefinition(
            id = "slow_heavy",
            className = baseTank.className,
            radius = 14.0,
            displayRadius = 14.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(
                type = MovementType.LAND,
                moveSpeed = 0.60,
                moveAccelerationSpeed = 0.06,
                moveDecelerationSpeed = 0.10,
                maxTurnSpeed = 2.4,
                turnAcceleration = 0.25,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 320,
            combat = baseTank.combat?.copy(maxHp = 1800.0, attackRange = 110.0),
            durability = DurabilityProfile(1800.0, null),
            build = BuildProfile(800L, 0.012f),
            movementCollision = MovementCollisionShape.Circle(14.0),
            mass = 36_000.0,
        )

        val hoverUnitId = if ("hoverTank" in rawPack && "hoverTank" in tunedDefs) {
            val ht = tunedDefs.getValue("hoverTank")
            tunedDefs["hoverTank"] = UnitExhibitionGallery.withGallerySightRange(
                UnitDefinition(
                    id = ht.id,
                    className = ht.className,
                    radius = ht.radius,
                    displayRadius = ht.displayRadius,
                    totalFrames = ht.totalFrames,
                    imagePath = ht.imagePath,
                    imageScale = ht.imageScale,
                    movement = ht.movement.copy(moveSpeed = 1.55),
                    retainedUnconsumed = emptySet(),
                    fogOfWarSightRange = 320,
                    combat = ht.combat,
                    durability = ht.durability,
                    build = ht.build ?: BuildProfile(250L, 0.015f),
                    shadowImagePath = ht.shadowImagePath,
                    shield = ht.shield,
                    shieldImagePath = ht.shieldImagePath,
                    energy = ht.energy,
                    techLevel = ht.techLevel,
                    movementCollision = MovementCollisionShape.Circle(ht.radius),
                    mass = 2_400.0,
                ),
                minSightTiles = 320,
            )
            "hoverTank"
        } else {
            "fast_scout"
        }

        // Slender 84x20 capital ship for Station 7 (heavyBattleship when in pack, else escort_battleship)
        val battleshipId = if ("heavyBattleship" in rawPack && "heavyBattleship" in tunedDefs) {
            val hb = tunedDefs.getValue("heavyBattleship")
            tunedDefs["heavyBattleship"] = UnitDefinition(
                id = hb.id,
                className = hb.className,
                radius = hb.radius,
                displayRadius = hb.displayRadius,
                totalFrames = hb.totalFrames,
                imagePath = hb.imagePath,
                imageScale = hb.imageScale,
                movement = hb.movement.copy(
                    type = MovementType.WATER,
                    moveSpeed = 1.08,
                    moveAccelerationSpeed = 0.04,
                    moveDecelerationSpeed = 0.08,
                    maxTurnSpeed = 1.48,
                    turnAcceleration = 0.12,
                    reverseSpeedPercentage = 0.55,
                    canTurnInPlace = false,
                    linearThrottle = true,
                ),
                retainedUnconsumed = emptySet(),
                fogOfWarSightRange = 320,
                combat = hb.combat,
                durability = hb.durability,
                build = BuildProfile(450L, 0.0042f),
                directHitTargetKind = hb.directHitTargetKind,
                authoredWaterCombat = hb.authoredWaterCombat,
                shadowImagePath = hb.shadowImagePath,
                shield = hb.shield,
                shieldImagePath = hb.shieldImagePath,
                transportSlots = hb.transportSlots,
                selfRegenRate = hb.selfRegenRate,
                techLevel = hb.techLevel,
                movementCollision = MovementCollisionShape.Rectangle(length = 84.0, width = 20.0),
                mass = 40_000.0,
            )
            "heavyBattleship"
        } else {
            val eb = tunedDefs["escort_battleship"] ?: baseTank
            tunedDefs["escort_battleship"] = UnitDefinition(
                id = "escort_battleship",
                className = eb.className,
                radius = 24.0,
                displayRadius = 24.0,
                totalFrames = eb.totalFrames,
                imagePath = eb.imagePath,
                imageScale = eb.imageScale,
                movement = eb.movement.copy(
                    type = MovementType.WATER,
                    moveSpeed = 1.08,
                    moveAccelerationSpeed = 0.04,
                    moveDecelerationSpeed = 0.08,
                    maxTurnSpeed = 1.48,
                    turnAcceleration = 0.12,
                    slidingMode = false,
                    ignoringBody = false,
                    reverseSpeedPercentage = 0.55,
                    canTurnInPlace = false,
                    linearThrottle = true,
                ),
                retainedUnconsumed = emptySet(),
                fogOfWarSightRange = 320,
                combat = eb.combat ?: baseTank.combat,
                durability = DurabilityProfile(2200.0, null),
                build = BuildProfile(450L, 0.0042f),
                movementCollision = MovementCollisionShape.Rectangle(length = 84.0, width = 20.0),
                mass = 40_000.0,
            )
            "escort_battleship"
        }

        // Light boat for Station 6 sea factory & Station 7 sweep/buoyant trials:
        // Prefer authentic gunBoat (reforge:core) / gunboat (phase-seven-sandbox), else hovercraft, else escort_gunboat.
        val gunboatKey = listOf("gunBoat", "gunboat").firstOrNull { it in rawPack && it in tunedDefs }
        val lightBoatId = when {
            gunboatKey != null -> {
                val gb = tunedDefs.getValue(gunboatKey)
                tunedDefs[gunboatKey] = UnitDefinition(
                    id = gb.id,
                    className = gb.className,
                    radius = gb.radius,
                    displayRadius = gb.displayRadius,
                    totalFrames = gb.totalFrames,
                    imagePath = gb.imagePath,
                    imageScale = gb.imageScale,
                    movement = gb.movement.copy(
                        type = MovementType.WATER,
                        moveSpeed = 1.45,
                        moveAccelerationSpeed = 0.06,
                        moveDecelerationSpeed = 0.16,
                        maxTurnSpeed = 2.8,
                        turnAcceleration = 0.35,
                        reverseSpeedPercentage = 0.55,
                        linearThrottle = true,
                    ),
                    retainedUnconsumed = emptySet(),
                    fogOfWarSightRange = 320,
                    combat = gb.combat,
                    durability = gb.durability,
                    build = BuildProfile(280L, 0.0042f),
                    directHitTargetKind = gb.directHitTargetKind,
                    authoredWaterCombat = gb.authoredWaterCombat,
                    shadowImagePath = gb.shadowImagePath,
                    techLevel = gb.techLevel,
                    movementCollision = MovementCollisionShape.Rectangle(length = 28.0, width = 13.0),
                    mass = 1_800.0,
                )
                gunboatKey
            }
            "hovercraft" in rawPack && "hovercraft" in tunedDefs -> {
                val hc = tunedDefs.getValue("hovercraft")
                tunedDefs["hovercraft"] = UnitDefinition(
                    id = hc.id,
                    className = hc.className,
                    radius = hc.radius,
                    displayRadius = hc.displayRadius,
                    totalFrames = hc.totalFrames,
                    imagePath = hc.imagePath,
                    imageScale = hc.imageScale,
                    movement = baseTank.movement.copy(
                        type = MovementType.WATER,
                        hover = null,
                        moveSpeed = 1.45,
                        moveAccelerationSpeed = 0.06,
                        moveDecelerationSpeed = 0.16,
                        maxTurnSpeed = 2.8,
                        turnAcceleration = 0.35,
                        slidingMode = false,
                        ignoringBody = false,
                        reverseSpeedPercentage = 0.55,
                        linearThrottle = true,
                    ),
                    retainedUnconsumed = emptySet(),
                    fogOfWarSightRange = 320,
                    combat = baseTank.combat?.copy(
                        maxHp = 320.0,
                        turretImagePath = null,
                        namedWeapons = null,
                        deadImagePath = hc.durability?.deadImagePath,
                    ),
                    durability = DurabilityProfile(320.0, hc.durability?.deadImagePath),
                    build = BuildProfile(280L, 0.0042f),
                    shadowImagePath = hc.shadowImagePath,
                    techLevel = hc.techLevel,
                    movementCollision = MovementCollisionShape.Rectangle(length = 28.0, width = 13.0),
                    mass = 1_800.0,
                )
                "hovercraft"
            }
            else -> {
                val eg = tunedDefs["escort_gunboat"] ?: baseTank
                tunedDefs["escort_gunboat"] = UnitDefinition(
                    id = "escort_gunboat",
                    className = eg.className,
                    radius = 12.0,
                    displayRadius = 12.0,
                    totalFrames = eg.totalFrames,
                    imagePath = eg.imagePath,
                    imageScale = eg.imageScale,
                    movement = eg.movement.copy(
                        type = MovementType.WATER,
                        moveSpeed = 1.45,
                        moveAccelerationSpeed = 0.06,
                        moveDecelerationSpeed = 0.16,
                        maxTurnSpeed = 2.8,
                        turnAcceleration = 0.35,
                        slidingMode = false,
                        ignoringBody = false,
                        reverseSpeedPercentage = 0.55,
                        linearThrottle = true,
                    ),
                    retainedUnconsumed = emptySet(),
                    fogOfWarSightRange = 320,
                    combat = eg.combat ?: baseTank.combat,
                    durability = DurabilityProfile(320.0, null),
                    build = BuildProfile(280L, 0.0042f),
                    movementCollision = MovementCollisionShape.Rectangle(length = 28.0, width = 13.0),
                    mass = 1_800.0,
                )
                "escort_gunboat"
            }
        }

        // Mech product for Station 6 rally factory (authentic mechGun with brisk buildSpeed if in pack, else c_tank)
        val mechProductId = if ("mechGun" in rawPack && "mechGun" in tunedDefs) {
            val mg = tunedDefs.getValue("mechGun")
            tunedDefs["mechGun"] = UnitExhibitionGallery.withGallerySightRange(
                mg.let { src ->
                    UnitDefinition(
                        id = src.id,
                        className = src.className,
                        radius = src.radius,
                        displayRadius = src.displayRadius,
                        totalFrames = src.totalFrames,
                        imagePath = src.imagePath,
                        imageScale = src.imageScale,
                        movement = src.movement.copy(moveSpeed = 1.15),
                        retainedUnconsumed = src.retainedUnconsumed,
                        fogOfWarSightRange = 320,
                        combat = src.combat,
                        durability = src.durability,
                        build = BuildProfile(250L, 0.015f),
                        mech = src.mech,
                        shadowImagePath = src.shadowImagePath,
                        techLevel = src.techLevel,
                        mass = src.mass,
                    )
                },
                minSightTiles = 320,
            )
            "mechGun"
        } else {
            "c_tank"
        }

        // Sea product for Station 6 coastal harbor factory (must satisfy AuthorFactoryRules.accepts(NATIVE_SEA): WATER && combat != null)
        val seaProductId = when {
            tunedDefs[lightBoatId]?.let { it.movement.type == MovementType.WATER && it.combat != null } == true -> lightBoatId
            tunedDefs[battleshipId]?.combat != null -> battleshipId
            else -> lightBoatId
        }

        // Station 6 Factories: Configure authentic landFactory / mechFactory / seaFactory IDs via AuthorFactoryRules
        // so both SimulationContext validation (including rallyEnabled = true on mechFactory!) AND client visual slot binding succeed 100%.
        val landFacId = if ("landFactory" in rawPack) "landFactory" else "corridor_land_factory"
        val rawLandFac = rawPack["landFactory"]
        tunedDefs[landFacId] = UnitDefinition(
            id = landFacId,
            className = "AuthoredBuilding",
            radius = 30.0,
            displayRadius = 30.0,
            totalFrames = rawLandFac?.totalFrames ?: 1,
            imagePath = rawLandFac?.imagePath ?: baseTank.imagePath,
            imageScale = rawLandFac?.imageScale ?: 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 320,
            combat = null,
            durability = DurabilityProfile(1200.0, rawLandFac?.durability?.deadImagePath),
            building = BuildingProfile(
                footprint = BuildingFootprint(-1, -1, 1, 1),
                placementFootprint = BuildingFootprint(-1, -1, 1, 3),
                foundationMovementType = MovementType.LAND,
                backImagePath = rawLandFac?.building?.backImagePath,
            ),
            production = ProductionProfile(listOf("c_tank"), FactoryExitProfile.NATIVE_LAND, speedMultiplier = 1f, rallyEnabled = false),
            construction = ConstructionProfile(700L, 0.002f),
        )

        val mechFacId = if ("mechFactory" in rawPack) "mechFactory" else "corridor_mech_factory"
        val rawMechFac = rawPack["mechFactory"]
        tunedDefs[mechFacId] = UnitDefinition(
            id = mechFacId,
            className = "AuthoredBuilding",
            radius = 30.0,
            displayRadius = 30.0,
            totalFrames = rawMechFac?.totalFrames ?: 1,
            imagePath = rawMechFac?.imagePath ?: baseTank.imagePath,
            imageScale = rawMechFac?.imageScale ?: 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 320,
            combat = null,
            durability = DurabilityProfile(1800.0, rawMechFac?.durability?.deadImagePath),
            building = BuildingProfile(
                footprint = BuildingFootprint(-1, -1, 1, 1),
                placementFootprint = BuildingFootprint(-1, -1, 1, 3),
                foundationMovementType = MovementType.LAND,
                backImagePath = rawMechFac?.building?.backImagePath,
            ),
            production = ProductionProfile(listOf(mechProductId), FactoryExitProfile.CUSTOM_MECH, speedMultiplier = 1f, rallyEnabled = true),
            construction = ConstructionProfile(1000L, 0.002f),
        )

        val seaFacId = if ("seaFactoryT2" in rawPack) "seaFactoryT2" else if ("seaFactory" in rawPack) "seaFactory" else "corridor_sea_factory"
        val rawSeaFac = rawPack[seaFacId]
        val useAuthoredSeaFac = tunedDefs[seaProductId]?.let { it.movement.type == MovementType.WATER && it.combat != null } == true
        tunedDefs[seaFacId] = UnitDefinition(
            id = seaFacId,
            className = "AuthoredBuilding",
            radius = 30.0,
            displayRadius = 30.0,
            totalFrames = rawSeaFac?.totalFrames ?: 1,
            imagePath = rawSeaFac?.imagePath ?: baseTank.imagePath,
            imageScale = rawSeaFac?.imageScale ?: 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 320,
            combat = null,
            durability = DurabilityProfile(1400.0, rawSeaFac?.durability?.deadImagePath),
            building = BuildingProfile(
                footprint = BuildingFootprint(-1, -1, 1, 1),
                placementFootprint = BuildingFootprint(-1, -1, 1, 3),
                foundationMovementType = if (useAuthoredSeaFac) MovementType.WATER else MovementType.LAND,
                backImagePath = rawSeaFac?.building?.backImagePath,
            ),
            production = if (useAuthoredSeaFac) {
                ProductionProfile(listOf(seaProductId), FactoryExitProfile.NATIVE_SEA, speedMultiplier = 1f, rallyEnabled = false)
            } else {
                ProductionProfile(listOf("c_tank"), FactoryExitProfile.NATIVE_LAND, speedMultiplier = 1f, rallyEnabled = false)
            },
            construction = ConstructionProfile(1200L, 0.002f),
        )

        val hasRealSub = "attackSubmarine" in rawPack && "attackSubmarine" in tunedDefs

        val units = buildList {
            // 1. Station 1: 32 c_tanks in neat 4x8 Idle formation spanning across the 1-tile, 3-tile, and 5-tile gates
            for (i in 0 until S1_CROWD_COUNT) {
                val col = i / 8
                val row = i % 8
                val spawnY = if (row == 0 && col < 2) 128.0 else 158.0 + row * 26.0
                add(
                    UnitSpawn(
                        unitId = String.format("s1-tank-%02d", i),
                        ownerPlayerId = "p1",
                        typeId = "c_tank",
                        position = Position(450.0 - col * 28.0, spawnY),
                        heading = 90.0,
                        pacifistShowcase = true,
                    )
                )
            }

            // 2. Station 2: Opposed single-lane 1-tile bridge crossing & mouth yielding (exact narrow-bridge-yield geometry)
            // s2-east-0 starts on the west bridge span (x=1985 inside x=1960..2060) while s2-west-0 approaches from x=2128 and yields outside the east mouth!
            add(UnitSpawn("s2-east-0", "p1", "c_tank", Position(1985.0, 210.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s2-west-0", "p1", "c_tank", Position(2128.0, 210.0), 270.0, pacifistShowcase = true))

            // 3. Station 3: 4 slow_heavy ahead + 8 fast_scout & 4 hoverTank behind in 12-tile corridor (y = 520..760)
            for (i in 0 until 4) {
                add(UnitSpawn("s3-heavy-$i", "p1", "slow_heavy", Position(310.0, 566.0 + i * 44.0), 90.0, pacifistShowcase = true))
            }
            for (i in 0 until 8) {
                val c = i / 4
                val r = i % 4
                add(UnitSpawn("s3-scout-$i", "p1", "fast_scout", Position(165.0 - c * 28.0, 560.0 + r * 40.0), 90.0, pacifistShowcase = true))
            }
            for (i in 0 until 4) {
                add(UnitSpawn("s3-hover-$i", "p1", hoverUnitId, Position(105.0, 566.0 + i * 44.0), 90.0, pacifistShowcase = true))
            }

            // 4. Station 4: 100 c_tanks in neat 25x4 corridor-aligned column facing the undersized 8x4 cul-de-sac pocket (mouth x=2120)
            for (i in 0 until 100) {
                val col = i / 4
                val row = i % 4
                add(
                    UnitSpawn(
                        unitId = String.format("s4-cds-%02d", i),
                        ownerPlayerId = "p1",
                        typeId = "c_tank",
                        position = Position(2000.0 - col * 26.0, 606.0 + row * 22.0),
                        heading = 90.0,
                        pacifistShowcase = true,
                    )
                )
            }

            // 5. Station 5: 5 fast_scout ranged escorts intentionally 145px AHEAD of 5 slow_heavy vanguards (y = 950..1180)
            for (i in 0 until 5) {
                add(UnitSpawn("s5-light-$i", "p1", "fast_scout", Position(300.0, 998.0 + i * 34.0), 90.0, pacifistShowcase = true))
            }
            for (i in 0 until 5) {
                add(UnitSpawn("s5-heavy-$i", "p1", "slow_heavy", Position(155.0, 976.0 + i * 46.0), 90.0, pacifistShowcase = true))
            }

            // 6. Station 6: Three full-height bays — Land Factory (south fan-out), Mech Factory (north exit + north rally merge), Sea Factory (harbor berths)
            add(UnitSpawn("s6-land-factory", "p1", landFacId, Position(1480.0, 930.0), 180.0, pacifistShowcase = true))
            // FactoryExitProfile.CUSTOM_MECH exits along factory.heading + 180.0 -> heading = 180.0 exits straight North (0.0) toward (1890, 935)!
            add(UnitSpawn("s6-mech-factory", "p1", mechFacId, Position(1890.0, 1210.0), 180.0, pacifistShowcase = true))
            if (mechProductId != "c_tank") {
                add(UnitSpawn("s6-mech-guide", "p1", mechProductId, Position(2030.0, 900.0), 270.0, pacifistShowcase = true))
            }
            if (useAuthoredSeaFac) {
                add(UnitSpawn("s6-sea-factory", "p1", seaFacId, Position(2330.0, 950.0), 180.0, pacifistShowcase = true))
            } else {
                add(UnitSpawn("s6-sea-factory", "p1", seaFacId, Position(1600.0, 930.0), 180.0, pacifistShowcase = true))
            }

            // 7. Station 7: Complex Bay & Slender Unit Trial Zone (cols 1..126, rows 66..96 -> y = 1320..1940)
            // 7A: West cliff dock reactive K-Turn (bow 4px from west cliff x=100, facing 270° West)
            add(UnitSpawn("s7-kturn-ship", "p1", battleshipId, Position(146.0, 1590.0), 270.0, pacifistShowcase = true))

            // 7B: Heavy battleship rotational/hull sweep push of 2 adjacent light craft (light craft remain Idle!)
            add(UnitSpawn("s7-sweep-ship", "p1", battleshipId, Position(640.0, 1455.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s7-light-0", "p1", lightBoatId, Position(676.0, 1471.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s7-light-1", "p1", lightBoatId, Position(604.0, 1439.0), 90.0, pacifistShowcase = true))

            // 7C: Submarine submerged directly beneath 3 tightly packed surface craft (BuoyantDepenetration; west bow at x=597 stays directly clickable)
            if (hasRealSub) {
                add(
                    UnitSpawn(
                        unitId = "s7-sub",
                        ownerPlayerId = "p1",
                        typeId = "attackSubmarine",
                        position = Position(610.0, 1790.0),
                        heading = 90.0,
                        initialSubmarineSurfaced = false,
                        pacifistShowcase = true,
                    )
                )
            }
            add(UnitSpawn("s7-pack-0", "p1", lightBoatId, Position(624.0, 1780.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s7-pack-1", "p1", lightBoatId, Position(624.0, 1800.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s7-pack-2", "p1", lightBoatId, Position(638.0, 1790.0), 90.0, pacifistShowcase = true))

            // 7D: 3 slender 84x20 capital ships in parallel lanes -> S-channel -> 180° U-bend -> North-aligned parallel berths
            add(UnitSpawn("s7-fleet-0", "p1", battleshipId, Position(1460.0, 1595.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s7-fleet-1", "p1", battleshipId, Position(1460.0, 1635.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s7-fleet-2", "p1", battleshipId, Position(1460.0, 1675.0), 90.0, pacifistShowcase = true))
        }

        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "allies"),
            Player("p2", PlayerControl.LOCAL, "allies"),
        )

        val activeTypeIds = LinkedHashSet<String>()
        for (u in units) {
            activeTypeIds += u.typeId
            tunedDefs[u.typeId]?.production?.unitTypeIds?.let(activeTypeIds::addAll)
        }
        val scopedDefs = LinkedHashMap<String, UnitDefinition>().apply {
            for (id in activeTypeIds) {
                tunedDefs[id]?.let { put(id, it) }
            }
        }

        return Scenario(
            scenarioId = SCENE_ID,
            map = map,
            unitDefinitions = scopedDefs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            economyContract = EconomyContract(players.associate { it.playerId to 120_000L }),
            maintenanceContract = null,
            combatContract = CombatContract(
                worldSeed = ScenarioCatalog.DEFAULT_WORLD_SEED.toInt(),
                initialFrameCounter = -1,
                unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (8L + idx) }.toMap(),
                nextObjectId = 8L + units.size,
            ),
        )
    }

    fun issueOrders(ctx: SimulationContext) {
        val w = ctx.world
        val scenDefs = checkNotNull(ctx.currentScenario).unitDefinitions
        val unitById = ctx.observe().units.associateBy { it.unitId }

        // Station 1: 32-tank crowd dynamic split across 1-tile, 3-tile, and 5-tile gates
        val s1Ids = (0 until S1_CROWD_COUNT).map { String.format("s1-tank-%02d", it) }
        val s1Target = Position(1180.0, 225.0)
        val s1Grp = checkNotNull(ctx.requestGroupMove("p1", s1Ids, s1Target))
        for (id in s1Ids) {
            check(ctx.submitGroupMove(MoveAction("s1-go-$id", "p1", id, s1Target, w), s1Grp) is ActionResult.Accepted)
        }

        // Station 2: Opposed crossing & east-mouth yielding over the 1-tile bridge
        check(ctx.submit(MoveAction("s2-e-0", "p1", "s2-east-0", Position(2240.0, 210.0), w)) is ActionResult.Accepted)
        check(ctx.submit(MoveAction("s2-w-0", "p1", "s2-west-0", Position(1780.0, 210.0), w)) is ActionResult.Accepted)

        // Station 3: Fast scouts + hover tanks overtaking slow heavies + seedless centripetal settling
        val s3Ids = (0 until 4).map { "s3-heavy-$it" } + (0 until 8).map { "s3-scout-$it" } + (0 until 4).map { "s3-hover-$it" }
        val s3Target = Position(1060.0, 640.0)
        val s3Grp = checkNotNull(ctx.requestGroupMove("p1", s3Ids, s3Target))
        for (id in s3Ids) check(ctx.submitGroupMove(MoveAction("s3-go-$id", "p1", id, s3Target, w), s3Grp) is ActionResult.Accepted)

        // Station 4: 100 c_tanks ordered deep into undersized 8x4 cul-de-sac pocket
        val s4Ids = (0 until 100).map { String.format("s4-cds-%02d", it) }
        val s4Target = Position(2220.0, 640.0)
        val s4Grp = checkNotNull(ctx.requestGroupMove("p1", s4Ids, s4Target))
        for (id in s4Ids) check(ctx.submitGroupMove(MoveAction("s4-go-$id", "p1", id, s4Target, w), s4Grp) is ActionResult.Accepted)

        // Station 5: Explicit Alt cohort escort (heavy vanguards overtake ranged escorts through canyon & reconverge)
        val s5Ids = (0 until 5).map { "s5-light-$it" } + (0 until 5).map { "s5-heavy-$it" }
        val s5Target = Position(1130.0, 1060.0)
        val s5Grp = checkNotNull(ctx.requestGroupMove("p1", s5Ids, s5Target, cohortEscort = true))
        for (id in s5Ids) {
            check(ctx.submitGroupMove(MoveAction("s5-go-$id", "p1", id, s5Target, w, cohortEscort = true), s5Grp) is ActionResult.Accepted)
        }

        // Station 6: Land no-rally fan-out (4 units) + Mech north-exit rally continuous merge (4 units) + Sea harbor parallel berths (5 ships)
        val landFac = unitById.getValue("s6-land-factory")
        val landProd = scenDefs.getValue(landFac.typeId).production!!.unitTypeIds.first()
        for (i in 0 until 4) {
            val nonce = String.format("c02000610000000000000000000000%02x", i)
            check(ctx.submit(ProduceAction("s6-land-p-$i", "p1", "s6-land-factory", landProd, nonce, w)) is ActionResult.Accepted)
        }

        val mechFac = unitById.getValue("s6-mech-factory")
        val mechProd = scenDefs.getValue(mechFac.typeId).production!!.unitTypeIds.first()
        check(
            ctx.submit(
                UnitAction(
                    actionId = "s6-mech-rally",
                    actorPlayerId = "p1",
                    unitId = "s6-mech-factory",
                    actionName = "setRally",
                    world = w,
                    target = Position(1890.0, 935.0),
                )
            ) is ActionResult.Accepted
        )
        for (i in 0 until 4) {
            val nonce = String.format("c02000620000000000000000000000%02x", i)
            check(ctx.submit(ProduceAction("s6-mech-p-$i", "p1", "s6-mech-factory", mechProd, nonce, w)) is ActionResult.Accepted)
        }

        val seaFac = unitById.getValue("s6-sea-factory")
        val seaProd = scenDefs.getValue(seaFac.typeId).production!!.unitTypeIds.first()
        for (i in 0 until 5) {
            val nonce = String.format("c02000630000000000000000000000%02x", i)
            check(ctx.submit(ProduceAction("s6-sea-p-$i", "p1", "s6-sea-factory", seaProd, nonce, w)) is ActionResult.Accepted)
        }

        // Station 7:
        // 7A: West cliff dock reactive K-Turn escape straight East out of cove
        check(ctx.submit(MoveAction("s7-kturn-go", "p1", "s7-kturn-ship", Position(410.0, 1590.0), w)) is ActionResult.Accepted)
        // 7B: Heavy battleship sharp south-east turn sweeping adjacent Idle light boats aside
        check(ctx.submit(MoveAction("s7-sweep-go", "p1", "s7-sweep-ship", Position(860.0, 1600.0), w)) is ActionResult.Accepted)
        // 7C: Submarine buoyant surfacing push beneath 3 tightly packed surface craft + fleet transit
        if ("s7-sub" in unitById) {
            check(ctx.submit(SubmarineDepthAction("s7-sub-surf", "p1", "s7-sub", surface = true, world = w)) is ActionResult.Accepted)
            check(ctx.submit(MoveAction("s7-sub-go", "p1", "s7-sub", Position(975.0, 1735.0), w)) is ActionResult.Accepted)
        }
        val s7Pack = listOf("s7-pack-0", "s7-pack-1", "s7-pack-2")
        val s7PackTarget = Position(920.0, 1820.0)
        val s7PackGrp = checkNotNull(ctx.requestGroupMove("p1", s7Pack, s7PackTarget))
        for (id in s7Pack) check(ctx.submitGroupMove(MoveAction("s7-p-$id", "p1", id, s7PackTarget, w), s7PackGrp) is ActionResult.Accepted)

        // 7D: 3-battleship parallel fleet -> S-channel -> 180° U-bend -> North-aligned parallel anchorage
        val s7Fleet = listOf("s7-fleet-0", "s7-fleet-1", "s7-fleet-2")
        val s7Anchorage = Position(2330.0, 1385.0)
        val s7FleetGrp = checkNotNull(ctx.requestGroupMove("p1", s7Fleet, s7Anchorage))
        for (id in s7Fleet) check(ctx.submitGroupMove(MoveAction("s7-f-$id", "p1", id, s7Anchorage, w), s7FleetGrp) is ActionResult.Accepted)
    }

    fun assertOutcome(seq: DiagnosticSequenceProjection): List<String> {
        val errs = mutableListOf<String>()
        val first = seq.frames.first()
        val last = seq.frames.last()
        val firstById = first.units.associateBy { it.unitId }
        val byId = last.units.associateBy { it.unitId }

        // Station 1: All 32 tanks arrived east of wall AND split dynamically across all 3 gates (1-tile, 3-tile, 5-tile)
        val s1Units = (0 until S1_CROWD_COUNT).mapNotNull { byId[String.format("s1-tank-%02d", it)] }
        val s1Arrived = s1Units.count { it.target == null && it.center.x >= 980.0 }
        if (s1Arrived != S1_CROWD_COUNT) {
            errs += "Station 1 expected $S1_CROWD_COUNT/$S1_CROWD_COUNT tanks arrived east of 3-gate wall, got $s1Arrived/$S1_CROWD_COUNT"
        }
        val g1 = seq.gateSummaries.firstOrNull { it.gateId == "s1-gate-1tile" }?.sternExitedCount ?: 0
        val g3 = seq.gateSummaries.firstOrNull { it.gateId == "s1-gate-3tile" }?.sternExitedCount ?: 0
        val g5 = seq.gateSummaries.firstOrNull { it.gateId == "s1-gate-5tile" }?.sternExitedCount ?: 0
        if (g1 <= 0 || g3 <= 0 || g5 <= 0) {
            errs += "Station 1 expected dynamic crowd split through all 3 gates (1-tile=$g1, 3-tile=$g3, 5-tile=$g5)"
        }
        if (g1 + g3 + g5 < S1_CROWD_COUNT) {
            errs += "Station 1 expected total stern exits across 3 gates >= $S1_CROWD_COUNT, got ${g1 + g3 + g5} ($g1+$g3+$g5)"
        }

        // Station 2: Opposed single-lane 1-tile bridge crossing & mouth yielding
        val s2e = byId["s2-east-0"]
        if (s2e == null || s2e.target != null || s2e.center.x < 2180.0) {
            errs += "Station 2 eastbound s2-east-0 failed 1-tile bridge crossing: center=${s2e?.center}, target=${s2e?.target}"
        }
        val s2w = byId["s2-west-0"]
        if (s2w == null || s2w.target != null || s2w.center.x > 1880.0) {
            errs += "Station 2 westbound s2-west-0 failed 1-tile bridge yielding/crossing: center=${s2w?.center}, target=${s2w?.target}"
        }

        // Station 3: Fast units overtake slow heavies mid-corridor and all 16 settle in a compact centripetal cluster
        val s3OvertakeObserved = seq.frames.any { f ->
            val avgFastX = f.units.filter { it.unitId.startsWith("s3-scout-") || it.unitId.startsWith("s3-hover-") }.map { it.center.x }.average()
            val avgHeavyX = f.units.filter { it.unitId.startsWith("s3-heavy-") }.map { it.center.x }.average()
            avgFastX.isFinite() && avgHeavyX.isFinite() && avgHeavyX >= 420.0 && avgFastX > avgHeavyX + 45.0
        }
        if (!s3OvertakeObserved) {
            errs += "Station 3 fast scouts/hovers failed to overtake slow heavies inside corridor"
        }
        val s3Ids = (0 until 4).map { "s3-heavy-$it" } + (0 until 8).map { "s3-scout-$it" } + (0 until 4).map { "s3-hover-$it" }
        for (id in s3Ids) {
            val u = byId[id]
            if (u == null || u.target != null || hypot(u.center.x - 1060.0, u.center.y - 640.0) > 125.0) {
                errs += "Station 3 unit $id failed seedless centripetal settling: center=${u?.center}, target=${u?.target}"
            }
        }

        // Station 4: 100 tanks cul-de-sac deepest-first fill & outward overflow settling (0 active movers)
        val s4Units = (0 until 100).mapNotNull { byId[String.format("s4-cds-%02d", it)] }
        val s4Settled = s4Units.count { it.target == null }
        val s4InsidePocket = s4Units.count { it.center.x >= 2120.0 }
        if (s4Settled != 100) {
            errs += "Station 4 expected 100/100 cul-de-sac overflow units settled, got $s4Settled/100"
        }
        if (s4InsidePocket !in 12..85) {
            errs += "Station 4 expected pocket interior saturated (12..85 inside) with clean exterior overflow, got inside=$s4InsidePocket/100"
        }

        // Station 5: Heavy vanguards overtake fast ranged escorts under Alt escort, then all 10 reconverge & settle
        val s5MidFrame = seq.frames.firstOrNull { f ->
            val heavies = f.units.filter { it.unitId.startsWith("s5-heavy-") }
            heavies.isNotEmpty() && heavies.map { it.center.x }.average() >= 680.0
        }
        if (s5MidFrame == null) {
            errs += "Station 5 heavy vanguard never exited canyon midline x=680"
        } else {
            val avgHeavyX = s5MidFrame.units.filter { it.unitId.startsWith("s5-heavy-") }.map { it.center.x }.average()
            val avgLightX = s5MidFrame.units.filter { it.unitId.startsWith("s5-light-") }.map { it.center.x }.average()
            if (avgHeavyX <= avgLightX + 20.0) {
                errs += "Station 5 expected heavy vanguard ahead of light escorts at canyon exit (heavyX=$avgHeavyX, lightX=$avgLightX)"
            }
        }
        for (i in 0 until 5) {
            for (prefix in listOf("s5-light-", "s5-heavy-")) {
                val u = byId["$prefix$i"]
                if (u == null || u.target != null || hypot(u.center.x - 1130.0, u.center.y - 1060.0) > 120.0) {
                    errs += "Station 5 escort unit $prefix$i failed reconvergence: center=${u?.center}, target=${u?.target}"
                }
            }
        }

        // Station 6: Land no-rally fan-out (4), Mech rally merge (4), Sea harbor parallel berths (5)
        val s6Land = last.units.filter { it.unitId.startsWith("produced:p1:c0200061") }
        val s6Mech = last.units.filter { it.unitId.startsWith("produced:p1:c0200062") }
        val s6Sea = last.units.filter { it.unitId.startsWith("produced:p1:c0200063") }
        if (s6Land.size != 4 || s6Land.any { it.target != null }) {
            errs += "Station 6 expected 4 settled no-rally land factory units, got count=${s6Land.size}, moving=${s6Land.count { it.target != null }}"
        } else {
            val spanX = (s6Land.maxOf { it.center.x } - s6Land.minOf { it.center.x })
            val spanY = (s6Land.maxOf { it.center.y } - s6Land.minOf { it.center.y })
            if (spanX + spanY < 28.0) errs += "Station 6 land no-rally units failed to fan out (span=${spanX + spanY})"
        }
        if (s6Mech.size != 4 || s6Mech.any { it.target != null || hypot(it.center.x - 1890.0, it.center.y - 935.0) > 95.0 }) {
            errs += "Station 6 expected 4 settled rally-merged mech units at (1890, 935), got ${s6Mech.map { "${it.unitId}@${it.center}(t=${it.target})" }}"
        }
        if (s6Sea.size != 5 || s6Sea.any { it.target != null }) {
            errs += "Station 6 expected 5 settled harbor-berthed sea units, got count=${s6Sea.size}, moving=${s6Sea.count { it.target != null }}"
        }

        // Station 7:
        // 7A: K-Turn astern retreat away from west cliff (x increases >= 14px while bow still points West) + clean arrival
        val f0KTurnX = firstById["s7-kturn-ship"]?.center?.x ?: 146.0
        val s7KTurnAstern = seq.frames.any { f ->
            f.stepIndex in 1L..260L && f.units.firstOrNull { it.unitId == "s7-kturn-ship" }?.let { u ->
                (u.velocityVector.x > 0.05 || u.center.x >= f0KTurnX + 14.0) && abs(ScreenPlane.difference(u.heading, 270.0)) < 85.0
            } == true
        }
        if (!s7KTurnAstern) {
            errs += "Station 7A s7-kturn-ship did not execute astern K-Turn retreat inside west cove"
        }
        val kShip = byId["s7-kturn-ship"]
        if (kShip == null || kShip.target != null || hypot(kShip.center.x - 410.0, kShip.center.y - 1590.0) > 65.0) {
            errs += "Station 7A s7-kturn-ship failed cove exit arrival: center=${kShip?.center}, target=${kShip?.target}"
        }

        // 7B: Mass-ratio sweep push displaced Idle light boat(s) cleanly without snagging
        val sweepShip = byId["s7-sweep-ship"]
        if (sweepShip == null || sweepShip.target != null || hypot(sweepShip.center.x - 860.0, sweepShip.center.y - 1600.0) > 65.0) {
            errs += "Station 7B s7-sweep-ship failed turn+transit: center=${sweepShip?.center}, target=${sweepShip?.target}"
        }
        val lightDisplaced = listOf("s7-light-0", "s7-light-1").maxOfOrNull { lid ->
            val p0 = firstById[lid]?.center
            val p1 = byId[lid]?.center
            if (p0 != null && p1 != null) hypot(p1.x - p0.x, p1.y - p0.y) else 0.0
        } ?: 0.0
        if (lightDisplaced < 1.5) {
            errs += "Station 7B expected heavy battleship turn to sweep adjacent light boat aside (>= 1.5px), got maxDisp=$lightDisplaced"
        }

        // 7C: Submarine started submerged, surfaced beneath packed surface boats, and arrived
        val f0Sub = firstById["s7-sub"]
        val endSub = byId["s7-sub"]
        if (f0Sub != null) {
            if (f0Sub.height > -7.5) errs += "Station 7C submarine expected to start submerged (<= -7.5), got ${f0Sub.height}"
            val surfaced = seq.frames.any { f ->
                f.stepIndex in 1L..180L && (f.units.firstOrNull { it.unitId == "s7-sub" }?.height ?: -8.0) >= -0.5
            }
            if (!surfaced) errs += "Station 7C submarine failed to surface beneath packed boats within 180 ticks"
            if (endSub == null || endSub.height < -0.5 || endSub.target != null || endSub.center.x < 920.0) {
                errs += "Station 7C submarine failed surface+transit: height=${endSub?.height}, center=${endSub?.center}, target=${endSub?.target}"
            }
        }
        for (id in listOf("s7-pack-0", "s7-pack-1", "s7-pack-2")) {
            val u = byId[id]
            if (u == null || u.target != null || u.center.x < 820.0) {
                errs += "Station 7C surface craft $id failed buoyant depenetration+transit: center=${u?.center}, target=${u?.target}"
            }
        }

        // 7D: All 3 slender capital ships rounded S-channel + 180° U-bend and berthed north-aligned in east anchorage
        for (i in 0 until 3) {
            val u = byId["s7-fleet-$i"]
            if (u == null || u.target != null || u.center.x < 2240.0 || hypot(u.center.x - 2330.0, u.center.y - 1385.0) > 155.0) {
                errs += "Station 7D ship s7-fleet-$i failed 180° U-bend anchorage arrival: center=${u?.center}, target=${u?.target}"
            } else if (abs(ScreenPlane.difference(u.heading, 0.0)) > 55.0) {
                errs += "Station 7D ship s7-fleet-$i failed north-aligned parallel berth lock: heading=${u.heading}"
            }
        }

        // Global invariant 1: Zero >2s red stalls across all frames on Stations 1, 2, 3, 5, 6, 7,
        // and 0 stalled units at settlement across all 7 stations (matching culdesac-overflow-100 contract on 100-unit pocket saturation).
        val maxNonPocketStalled = seq.frames.maxOfOrNull { f ->
            f.units.count { it.stalledHighlight && !it.unitId.startsWith("s4-cds-") }
        } ?: 0
        if (maxNonPocketStalled > 0) {
            val worst = seq.frames.first { f -> f.units.count { it.stalledHighlight && !it.unitId.startsWith("s4-cds-") } == maxNonPocketStalled }
            val details = worst.units.filter { it.stalledHighlight && !it.unitId.startsWith("s4-cds-") }.joinToString("; ") { su ->
                "${su.unitId}@${su.center}(hdg=${su.heading}, disp=${su.windowDisplacement}, rt=${su.route.size})"
            }
            errs += "Expected 0 >2s stalls across Stations 1-3 & 5-7, got maxStalled=$maxNonPocketStalled at step=${worst.stepIndex} [$details]"
        }
        if (last.stalledCount != 0) {
            errs += "Expected 0 stalled units at end of pathfinding-corridor, got ${last.stalledCount}"
        }

        // Global invariant 2 (ADR-024 §2.2 / I-2): Zero illegal same-layer inner rigid-core penetrations (> 0.5px) after surfacing/exit window (step >= 90)
        fun coreShape(shape: MovementCollisionShape): MovementCollisionShape = when (shape) {
            is MovementCollisionShape.Circle -> MovementCollisionShape.Circle(shape.radius * com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE)
            is MovementCollisionShape.Rectangle -> MovementCollisionShape.Rectangle(
                shape.length * com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE,
                shape.width * com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE,
            )
        }
        for (frame in seq.frames) {
            if (frame.stepIndex < 90L) continue
            val mobile = frame.units
            for (i in 0 until mobile.size) {
                val a = mobile[i]
                if (a.unitId.startsWith("produced:") && (a.center.y in 880.0..1045.0 || a.center.y in 1140.0..1265.0)) continue
                val aSub = a.height < -1.5
                val ca = coreShape(a.shape)
                for (j in i + 1 until mobile.size) {
                    val b = mobile[j]
                    if (b.unitId.startsWith("produced:") && (b.center.y in 880.0..1045.0 || b.center.y in 1140.0..1265.0)) continue
                    val bSub = b.height < -1.5
                    if (aSub != bSub) continue
                    if (abs(a.center.y - b.center.y) > a.boundingRadius + b.boundingRadius + 4.0) continue
                    if (abs(a.center.x - b.center.x) > a.boundingRadius + b.boundingRadius + 4.0) continue
                    val pen = (-CapsuleGeometry.clearance(ca, a.center, a.heading, coreShape(b.shape), b.center, b.heading)).coerceAtLeast(0.0)
                    if (pen > 0.5) {
                        errs += "Hard-core capsule penetration (${String.format("%.2f", pen)}px > 0.5px) between ${a.unitId} and ${b.unitId} at step=${frame.stepIndex}"
                        return errs
                    }
                }
            }
        }
        return errs
    }
}
