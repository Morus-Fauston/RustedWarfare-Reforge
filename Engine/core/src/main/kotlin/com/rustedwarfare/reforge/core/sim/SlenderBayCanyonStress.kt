package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import kotlin.math.hypot

/**
 * *Complex Bay & Canyon Slender Unit Stress Map* (`复杂海湾与峡谷修长单位压测图`, ENG-P020-005 / SPEC §4.5):
 *
 * Integrates all 6 slender-unit navigation & physical-kinematics trials on one composite coastal + canyon map:
 * 1. Narrow-bay `seaFactoryT2` continuous 6-ship launch & parallel berthing (`selectSeaFactoryParallelBerth`);
 * 2. Continuous S-channel reef waterway + `180°` U-bend reef peninsula funnel + $R_{\min}$ arc-fillet transit;
 * 3. Narrow 5-tile reef strait 2-ship opposed head-on lane split & zero-tangential-friction passing;
 * 4. Collinear (`一字`), parallel (`二字`), and T-bone (`丁字`) initial tight-pack escape & march;
 * 5. Submarine surfacing directly beneath 3 tightly packed surface warships (`BuoyantDepenetration`) + fleet march;
 * 6. Land slender heavy rig (`canTurnInPlace = false`, `linearThrottle = true`, `reverseSpeedPercentage = 0.55`)
 *    dead-end pocket reactive K-Turn escape & narrow canyon S-bend moving-arc turn.
 */
object SlenderBayCanyonStress {
    const val SCENE_ID: String = "slender-bay-canyon-stress"
    const val WIDTH_TILES: Int = 96
    const val HEIGHT_TILES: Int = 64
    const val DEFAULT_STEPS: Int = 2400

    fun buildMap(): MapDefinition {
        val w = WIDTH_TILES
        val h = HEIGHT_TILES
        val total = w * h
        val groundGids = IntArray(total) { 4 } // default deep water
        val landBlocked = BooleanArray(total) { true }
        val waterBlocked = BooleanArray(total) { false }
        val hoverBlocked = BooleanArray(total) { false }
        val waterCells = BooleanArray(total) { true }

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

        // Outer border walls
        for (c in 0 until w) {
            setWall(c, 0)
            setWall(c, h - 1)
        }
        for (r in 0 until h) {
            setWall(0, r)
            setWall(w - 1, r)
        }

        // Horizontal band walls separating the 4 vertical bands cleanly
        wallRect(1, 20, w - 2, 20)
        wallRect(1, 34, w - 2, 34)
        wallRect(1, 48, w - 2, 48)

        // --- Band 1 (rows 1..19): Station 1 Narrow Bay (cols 1..24) | Station 2 S-Channel + U-Bend (cols 26..81) | Reserve Lagoon (cols 83..94) ---
        wallRect(25, 1, 25, 19)
        wallRect(82, 1, 82, 19)

        // Station 1: Narrow harbor bay with sandy north shore + stone breakwaters framing seaFactoryT2
        landRect(1, 1, 24, 2, sand = true)
        waterRect(1, 3, 24, 19)
        wallRect(1, 3, 2, 19)
        wallRect(23, 3, 24, 19)

        // Station 2: S-channel reefs + 180-degree U-bend reef peninsula (cols 26..81, rows 1..19)
        waterRect(26, 1, 81, 19)
        // Reef 1 from north wall: leaves 10-tile south pass (rows 10..19)
        wallRect(43, 1, 44, 9)
        // Reef 2 from south wall: leaves 10-tile north pass (rows 1..10) -> crisp S-curve
        wallRect(56, 11, 57, 19)
        // Reef 3: 180-degree U-bend peninsula from north wall (cols 69..70, rows 1..9), ships round rows 10..19 into east anchorage
        wallRect(69, 1, 70, 9)

        // Reserve lagoon (cols 83..94, rows 1..19): north sandy terrace (rows 1..6) + south lagoon water (rows 7..19)
        landRect(83, 1, 94, 6, sand = true)
        waterRect(83, 7, 94, 19)

        // --- Band 2 (rows 21..33): Station 3 Opposed Narrow Strait (cols 1..45) | Station 4 Tight-Pack Escape (cols 47..94) ---
        wallRect(46, 21, 46, 33)
        waterRect(1, 21, 45, 33)
        // Narrow 7-tile (140px) strait at cols 17..29, rows 24..30 for two 84x20 capital ships head-on passing
        wallRect(17, 21, 29, 23)
        wallRect(17, 31, 29, 33)

        // Station 4 open basin (cols 47..94, rows 21..33)
        waterRect(47, 21, 94, 33)

        // --- Band 3 (rows 35..47): Station 5 Submarine Surfacing Beneath Packed Surface Warships (cols 1..94) ---
        waterRect(1, 35, 94, 47)

        // --- Band 4 (rows 49..62): Station 6 Land Slender Rig Dead-End K-Turn & S-Canyon Moving-Arc Turn ---
        landRect(1, 49, 94, 62, sand = false)
        // Canyon stone walls sculpting a dead-end west pocket (cols 5..16, rows 53..57) + S-canyon chicane
        wallRect(1, 49, 4, 62)
        wallRect(5, 49, 16, 52)
        wallRect(5, 58, 16, 62)
        // S-canyon north spur (cols 27..29, rows 49..54) -> leaves 8-tile south pass (rows 55..62)
        wallRect(27, 49, 29, 54)
        // S-canyon south spur (cols 42..44, rows 56..62) -> leaves 7-tile north pass (rows 49..55)
        wallRect(42, 56, 44, 62)
        // Sand road center stripe along canyon
        landRect(6, 55, 26, 56, sand = true)
        landRect(30, 56, 41, 57, sand = true)
        landRect(45, 53, 72, 55, sand = true)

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

    private fun cloneSlenderUnit(
        src: UnitDefinition,
        movement: MovementProfile,
        build: BuildProfile,
        collision: MovementCollisionShape,
        mass: Double,
        radiusOverride: Double? = null,
    ): UnitDefinition = UnitDefinition(
        id = src.id,
        className = src.className,
        radius = radiusOverride ?: src.radius,
        displayRadius = radiusOverride ?: src.displayRadius,
        totalFrames = src.totalFrames,
        imagePath = src.imagePath,
        imageScale = src.imageScale,
        movement = movement,
        retainedUnconsumed = emptySet(),
        fogOfWarSightRange = src.fogOfWarSightRange,
        combat = src.combat,
        durability = src.durability,
        build = build,
        directHitTargetKind = src.directHitTargetKind,
        authoredWaterCombat = src.authoredWaterCombat,
        shadowImagePath = src.shadowImagePath,
        shield = src.shield,
        shieldImagePath = src.shieldImagePath,
        transportSlots = src.transportSlots,
        selfRegenRate = src.selfRegenRate,
        techLevel = src.techLevel,
        movementCollision = collision,
        mass = mass,
    )

    fun buildScenario(definitions: Map<String, UnitDefinition>): Scenario {
        val map = buildMap()
        val tunedDefs = LinkedHashMap(definitions)

        val baseTank = tunedDefs["c_tank"] ?: tunedDefs.values.first { it.building == null }
        val slowHeavySrc = tunedDefs["slow_heavy"] ?: baseTank
        tunedDefs["slow_heavy"] = UnitDefinition(
            id = "slow_heavy",
            className = slowHeavySrc.className,
            radius = 16.0,
            displayRadius = 16.0,
            totalFrames = slowHeavySrc.totalFrames,
            imagePath = slowHeavySrc.imagePath,
            imageScale = slowHeavySrc.imageScale,
            movement = slowHeavySrc.movement.copy(
                type = MovementType.LAND,
                moveSpeed = 1.25,
                moveAccelerationSpeed = 0.08,
                moveDecelerationSpeed = 0.14,
                maxTurnSpeed = 2.1,
                turnAcceleration = 0.28,
                slidingMode = false,
                ignoringBody = false,
                reverseSpeedPercentage = 0.60,
                canTurnInPlace = false,
                linearThrottle = true,
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 18,
            combat = null,
            durability = DurabilityProfile(1800.0, null),
            build = slowHeavySrc.build ?: BuildProfile(800L, 0.01f),
            movementCollision = MovementCollisionShape.Rectangle(length = 42.0, width = 18.0),
            mass = 28_000.0,
        )

        val hasRealSeaFactoryT2 = "seaFactoryT2" in tunedDefs && "heavyBattleship" in tunedDefs
        val battleshipId = if ("heavyBattleship" in tunedDefs) "heavyBattleship" else "escort_battleship"
        val gunboatId = if ("gunboat" in tunedDefs) "gunboat" else "escort_gunboat"

        fun cloneBaySlenderUnit(
            src: UnitDefinition,
            movement: MovementProfile,
            build: BuildProfile,
            collision: MovementCollisionShape,
            mass: Double,
        ): UnitDefinition = UnitDefinition(
            id = src.id,
            className = src.className,
            radius = src.radius,
            displayRadius = src.displayRadius,
            totalFrames = src.totalFrames,
            imagePath = src.imagePath,
            imageScale = src.imageScale,
            movement = movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 120,
            combat = src.combat,
            durability = src.durability,
            build = build,
            directHitTargetKind = src.directHitTargetKind,
            authoredWaterCombat = src.authoredWaterCombat,
            shadowImagePath = src.shadowImagePath,
            shield = src.shield,
            shieldImagePath = src.shieldImagePath,
            transportSlots = src.transportSlots,
            selfRegenRate = src.selfRegenRate,
            techLevel = src.techLevel,
            movementCollision = collision,
            mass = mass,
        )

        if (battleshipId == "heavyBattleship") {
            val hb = tunedDefs.getValue("heavyBattleship")
            tunedDefs["heavyBattleship"] = cloneBaySlenderUnit(
                src = hb,
                movement = hb.movement.copy(
                    moveSpeed = 1.05,
                    moveAccelerationSpeed = 0.04,
                    moveDecelerationSpeed = 0.08,
                    maxTurnSpeed = 1.45,
                    turnAcceleration = 0.12,
                    reverseSpeedPercentage = 0.55,
                    canTurnInPlace = false,
                    linearThrottle = true,
                ),
                build = BuildProfile(500L, 0.012f),
                collision = MovementCollisionShape.Rectangle(length = 84.0, width = 20.0),
                mass = 40_000.0,
            )
        } else {
            val eb = tunedDefs[battleshipId] ?: baseTank
            tunedDefs[battleshipId] = UnitDefinition(
                id = battleshipId,
                className = eb.className,
                radius = 24.0,
                displayRadius = 24.0,
                totalFrames = eb.totalFrames,
                imagePath = eb.imagePath,
                imageScale = eb.imageScale,
                movement = eb.movement.copy(
                    type = MovementType.WATER,
                    moveSpeed = 1.05,
                    moveAccelerationSpeed = 0.04,
                    moveDecelerationSpeed = 0.08,
                    maxTurnSpeed = 1.45,
                    turnAcceleration = 0.12,
                    slidingMode = false,
                    ignoringBody = false,
                    reverseSpeedPercentage = 0.55,
                    canTurnInPlace = false,
                    linearThrottle = true,
                ),
                retainedUnconsumed = emptySet(),
                fogOfWarSightRange = 120,
                combat = null,
                durability = DurabilityProfile(2200.0, null),
                build = BuildProfile(500L, 0.012f),
                movementCollision = MovementCollisionShape.Rectangle(length = 84.0, width = 20.0),
                mass = 40_000.0,
            )
        }

        if (gunboatId == "gunboat") {
            val gb = tunedDefs.getValue("gunboat")
            tunedDefs["gunboat"] = cloneBaySlenderUnit(
                src = gb,
                movement = gb.movement.copy(
                    moveSpeed = 1.45,
                    moveAccelerationSpeed = 0.06,
                    moveDecelerationSpeed = 0.16,
                    maxTurnSpeed = 2.8,
                    turnAcceleration = 0.35,
                    reverseSpeedPercentage = 0.55,
                    linearThrottle = true,
                ),
                build = BuildProfile(300L, 0.0038f),
                collision = MovementCollisionShape.Rectangle(length = 28.0, width = 13.0),
                mass = 1_800.0,
            )
        } else if (gunboatId == "escort_gunboat") {
            val eg = tunedDefs[gunboatId] ?: baseTank
            tunedDefs[gunboatId] = UnitDefinition(
                id = gunboatId,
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
                fogOfWarSightRange = 120,
                combat = null,
                durability = DurabilityProfile(320.0, null),
                build = BuildProfile(300L, 0.0038f),
                techLevel = 1,
                movementCollision = MovementCollisionShape.Rectangle(length = 28.0, width = 13.0),
                mass = 1_800.0,
            )
        }
        if (hasRealSeaFactoryT2) {
            val sf = tunedDefs.getValue("seaFactoryT2")
            val sfProd = sf.production
            if (sfProd != null && gunboatId !in sfProd.unitTypeIds) {
                tunedDefs["seaFactoryT2"] = UnitDefinition(
                    id = sf.id,
                    className = sf.className,
                    radius = sf.radius,
                    displayRadius = sf.displayRadius,
                    totalFrames = sf.totalFrames,
                    imagePath = sf.imagePath,
                    imageScale = sf.imageScale,
                    movement = sf.movement,
                    retainedUnconsumed = sf.retainedUnconsumed,
                    fogOfWarSightRange = sf.fogOfWarSightRange,
                    combat = sf.combat,
                    durability = sf.durability,
                    build = sf.build,
                    construction = sf.construction,
                    building = sf.building,
                    production = ProductionProfile(
                        unitTypeIds = listOf(gunboatId) + sfProd.unitTypeIds,
                        exitProfile = sfProd.exitProfile,
                        speedMultiplier = sfProd.speedMultiplier,
                        rallyEnabled = sfProd.rallyEnabled,
                    ),
                    upgrades = sf.upgrades,
                    directHitTargetKind = sf.directHitTargetKind,
                    techLevel = sf.techLevel,
                )
            }
        }

        val hasRealSub = "attackSubmarine" in tunedDefs
        val units = buildList {
            // Station 1: Narrow-Bay Sea Factory (or pre-spawned dock cohort on minimal 1-unit test fixtures)
            if (hasRealSeaFactoryT2) {
                add(
                    UnitSpawn(
                        unitId = "s1-sea-factory",
                        ownerPlayerId = "p1",
                        typeId = "seaFactoryT2",
                        position = Position(250.0, 130.0),
                        heading = 180.0,
                        pacifistShowcase = true,
                    )
                )
                // Close transitive custom-action / product / upgrade references so client SandboxLoader's usedTypes filter stays valid
                val neededReserveIds = LinkedHashSet<String>()
                val bfs = ArrayDeque<String>()
                for (prodId in tunedDefs.getValue("seaFactoryT2").production?.unitTypeIds.orEmpty()) {
                    if (prodId in tunedDefs) bfs.addLast(prodId)
                }
                while (bfs.isNotEmpty()) {
                    val cur = bfs.removeFirst()
                    if (!neededReserveIds.add(cur)) continue
                    val d = tunedDefs[cur] ?: continue
                    d.production?.unitTypeIds?.forEach { if (it in tunedDefs) bfs.addLast(it) }
                    d.upgrades?.actions?.forEach { if (it.targetTypeId in tunedDefs) bfs.addLast(it.targetTypeId) }
                    d.afterburn?.let {
                        if (it.normalForm in tunedDefs) bfs.addLast(it.normalForm)
                        if (it.boostedForm in tunedDefs) bfs.addLast(it.boostedForm)
                    }
                    d.customActions?.actions?.forEach { act ->
                        act.targetTypeId?.takeIf { it in tunedDefs }?.let(bfs::addLast)
                        act.groundLaunch?.payloadUnitTypeId?.takeIf { it in tunedDefs }?.let(bfs::addLast)
                    }
                }
                neededReserveIds.remove(battleshipId)
                neededReserveIds.remove(gunboatId)
                if (hasRealSub) neededReserveIds.remove("attackSubmarine")

                var waterResIdx = 0
                var landResIdx = 0
                for (resTypeId in neededReserveIds) {
                    val rDef = tunedDefs.getValue(resTypeId)
                    val isWaterRes = rDef.movement.type == MovementType.WATER || rDef.foundationMovementType == MovementType.WATER
                    val pos = if (isWaterRes) {
                        val px = 1695.0 + (waterResIdx % 3) * 68.0
                        val py = 185.0 + (waterResIdx / 3) * 68.0
                        waterResIdx += 1
                        Position(px, py)
                    } else {
                        val px = 1695.0 + (landResIdx % 3) * 68.0
                        val py = 55.0 + (landResIdx / 3) * 50.0
                        landResIdx += 1
                        Position(px, py)
                    }
                    add(
                        UnitSpawn(
                            unitId = "s1-reserve-$resTypeId",
                            ownerPlayerId = "p1",
                            typeId = resTypeId,
                            position = pos,
                            heading = 90.0,
                            pacifistShowcase = true,
                            exhibitionHoldPosition = true,
                            exhibitionKeepAlive = true,
                        )
                    )
                }
            } else {
                for (i in 0 until 6) {
                    add(
                        UnitSpawn(
                            unitId = "s1-fallback-ship-$i",
                            ownerPlayerId = "p1",
                            typeId = gunboatId,
                            position = Position(150.0 + (i % 3) * 52.0, 120.0 + (i / 3) * 52.0),
                            heading = 180.0,
                            pacifistShowcase = true,
                        )
                    )
                }
            }

            // Station 2: S-Channel + 180-degree U-Bend Reef Waterway (3 slender capital ships in 3 parallel naval lanes)
            add(UnitSpawn("s2-ship-0", "p1", battleshipId, Position(630.0, 255.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s2-ship-1", "p1", battleshipId, Position(630.0, 295.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s2-ship-2", "p1", battleshipId, Position(630.0, 335.0), 90.0, pacifistShowcase = true))

            // Station 3: Narrow Strait 2-Ship Opposed Head-On Passing (meeting bow-to-bow in strait center y~545)
            add(UnitSpawn("s3-east", "p1", battleshipId, Position(190.0, 540.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s3-west", "p1", battleshipId, Position(780.0, 550.0), 270.0, pacifistShowcase = true))

            // Station 4: Collinear (一字), Parallel (二字), and T-Bone (丁字) Initial Tight-Pack Escape
            add(UnitSpawn("s4-col-0", "p1", gunboatId, Position(1030.0, 468.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s4-col-1", "p1", gunboatId, Position(1062.0, 468.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s4-par-0", "p1", gunboatId, Position(1050.0, 538.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s4-par-1", "p1", gunboatId, Position(1050.0, 554.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s4-tbone-0", "p1", gunboatId, Position(1030.0, 622.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s4-tbone-1", "p1", gunboatId, Position(1062.0, 622.0), 0.0, pacifistShowcase = true))

            // Station 5: Submarine Surfacing Directly Beneath Packed Surface Warships
            if (hasRealSub) {
                add(
                    UnitSpawn(
                        unitId = "s5-sub",
                        ownerPlayerId = "p1",
                        typeId = "attackSubmarine",
                        position = Position(340.0, 820.0),
                        heading = 90.0,
                        initialSubmarineSurfaced = false,
                        pacifistShowcase = true,
                    )
                )
            }
            add(UnitSpawn("s5-surf-0", "p1", gunboatId, Position(340.0, 804.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s5-surf-1", "p1", gunboatId, Position(340.0, 836.0), 90.0, pacifistShowcase = true))
            add(UnitSpawn("s5-surf-2", "p1", gunboatId, Position(374.0, 820.0), 90.0, pacifistShowcase = true))

            // Station 6: Land Slender Rig Dead-End K-Turn & Narrow S-Canyon Moving-Arc Turn
            add(UnitSpawn("s6-rig-kturn", "p1", "slow_heavy", Position(126.0, 1110.0), 270.0, pacifistShowcase = true))
            add(UnitSpawn("s6-rig-arc", "p1", "slow_heavy", Position(380.0, 1110.0), 90.0, pacifistShowcase = true))
        }

        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "allies"),
            Player("p2", PlayerControl.LOCAL, "allies"),
        )

        return Scenario(
            scenarioId = SCENE_ID,
            map = map,
            unitDefinitions = tunedDefs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            economyContract = EconomyContract(players.associate { it.playerId to 80_000L }),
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
        val obs = ctx.observe()
        val unitById = obs.units.associateBy { it.unitId }

        // Station 1: Queue 6 slender ships continuously from narrow-bay seaFactoryT2
        if ("s1-sea-factory" in unitById) {
            val scenDefs = checkNotNull(ctx.currentScenario).unitDefinitions
            val seaProds = scenDefs.getValue("seaFactoryT2").production?.unitTypeIds.orEmpty()
            val launchType = when {
                "gunboat" in seaProds && "gunboat" in scenDefs -> "gunboat"
                "escort_gunboat" in seaProds && "escort_gunboat" in scenDefs -> "escort_gunboat"
                "heavyBattleship" in seaProds && "heavyBattleship" in scenDefs -> "heavyBattleship"
                else -> seaProds.first()
            }
            for (i in 0 until 6) {
                val nonce = String.format("b02000500000000000000000000000%02x", i)
                val res = ctx.submit(
                    ProduceAction(
                        actionId = "s1-prod-$i",
                        actorPlayerId = "p1",
                        unitId = "s1-sea-factory",
                        productionTypeId = launchType,
                        unitNonce = nonce,
                        world = w,
                    )
                )
                check(res is ActionResult.Accepted) { "ProduceAction $i rejected: $res" }
            }
        } else {
            val fbIds = (0 until 6).map { "s1-fallback-ship-$it" }.filter { it in unitById }
            if (fbIds.isNotEmpty()) {
                val click = Position(270.0, 300.0)
                val grp = checkNotNull(ctx.requestGroupMove("p1", fbIds, click))
                for (id in fbIds) check(ctx.submitGroupMove(MoveAction("s1-fb-$id", "p1", id, click, w), grp) is ActionResult.Accepted)
            }
        }

        // Station 2: S-Channel + U-Bend fleet march into east anchorage via PaddedPortalFunnel + R_min filleting + parallel berths
        val s2Ids = listOf("s2-ship-0", "s2-ship-1", "s2-ship-2")
        val s2Click = Position(1530.0, 115.0)
        val s2Grp = checkNotNull(ctx.requestGroupMove("p1", s2Ids, s2Click))
        for (id in s2Ids) {
            check(ctx.submitGroupMove(MoveAction("s2-go-$id", "p1", id, s2Click, w), s2Grp) is ActionResult.Accepted)
        }

        // Station 3: Narrow strait opposed passing
        check(ctx.submit(MoveAction("s3-go-east", "p1", "s3-east", Position(780.0, 532.0), w)) is ActionResult.Accepted)
        check(ctx.submit(MoveAction("s3-go-west", "p1", "s3-west", Position(190.0, 558.0), w)) is ActionResult.Accepted)

        // Station 4: Collinear / Parallel / T-Bone escape & march
        val s4Col = listOf("s4-col-0", "s4-col-1")
        val s4ColGrp = checkNotNull(ctx.requestGroupMove("p1", s4Col, Position(1740.0, 468.0)))
        for (id in s4Col) check(ctx.submitGroupMove(MoveAction("s4-$id", "p1", id, Position(1740.0, 468.0), w), s4ColGrp) is ActionResult.Accepted)

        val s4Par = listOf("s4-par-0", "s4-par-1")
        val s4ParGrp = checkNotNull(ctx.requestGroupMove("p1", s4Par, Position(1740.0, 548.0)))
        for (id in s4Par) check(ctx.submitGroupMove(MoveAction("s4-$id", "p1", id, Position(1740.0, 548.0), w), s4ParGrp) is ActionResult.Accepted)

        val s4Tb = listOf("s4-tbone-0", "s4-tbone-1")
        val s4TbGrp = checkNotNull(ctx.requestGroupMove("p1", s4Tb, Position(1740.0, 625.0)))
        for (id in s4Tb) check(ctx.submitGroupMove(MoveAction("s4-$id", "p1", id, Position(1740.0, 625.0), w), s4TbGrp) is ActionResult.Accepted)

        // Station 5: Submarine emergency surface beneath packed warships + fleet transit
        if ("s5-sub" in unitById) {
            check(ctx.submit(SubmarineDepthAction("s5-surface", "p1", "s5-sub", surface = true, world = w)) is ActionResult.Accepted)
            check(ctx.submit(MoveAction("s5-sub-go", "p1", "s5-sub", Position(1020.0, 820.0), w)) is ActionResult.Accepted)
        }
        val s5Surf = listOf("s5-surf-0", "s5-surf-1", "s5-surf-2")
        val s5Grp = checkNotNull(ctx.requestGroupMove("p1", s5Surf, Position(920.0, 820.0)))
        for (id in s5Surf) check(ctx.submitGroupMove(MoveAction("s5-$id", "p1", id, Position(920.0, 820.0), w), s5Grp) is ActionResult.Accepted)

        // Station 6: Land slender rig dead-end K-Turn + S-canyon moving-arc turn
        check(ctx.submit(MoveAction("s6-kturn-go", "p1", "s6-rig-kturn", Position(1240.0, 1095.0), w)) is ActionResult.Accepted)
        check(ctx.submit(MoveAction("s6-arc-go", "p1", "s6-rig-arc", Position(1320.0, 1135.0), w)) is ActionResult.Accepted)
    }

    fun assertOutcome(seq: DiagnosticSequenceProjection): List<String> {
        val errs = mutableListOf<String>()
        val first = seq.frames.first()
        val last = seq.frames.last()
        val byId = last.units.associateBy { it.unitId }

        // 1. Station 1: All 6 narrow-bay ships spawned and berthed cleanly in the harbor without remaining active/stalled
        val producedShips = last.units.filter { it.unitId.startsWith("produced:p1:b020005") || it.unitId.startsWith("s1-fallback-ship-") }
        if (producedShips.size != 6) {
            errs += "Station 1 expected 6 narrow-bay ships launched, got ${producedShips.size}"
        } else if (producedShips.any { it.target != null }) {
            errs += "Station 1 expected all 6 narrow-bay ships settled in parallel berths, still moving=${producedShips.filter { it.target != null }.map { it.unitId }}"
        }

        // 2. Station 2: All 3 S-channel + U-bend warships arrived in east anchorage facing north (x > 1425, y < 210)
        for (i in 0 until 3) {
            val u = byId["s2-ship-$i"]
            if (u == null || u.target != null || u.center.x < 1425.0 || hypot(u.center.x - 1530.0, u.center.y - 115.0) > 150.0) {
                errs += "Station 2 ship s2-ship-$i failed U-bend arrival: center=${u?.center}, target=${u?.target}"
            } else if (kotlin.math.abs(ScreenPlane.difference(u.heading, 0.0)) > 48.0) {
                errs += "Station 2 ship s2-ship-$i failed north-aligned parallel anchorage lock: heading=${u.heading}"
            }
        }

        // 3. Station 3: Both opposed narrow-strait ships passed each other and arrived
        val s3East = byId["s3-east"]
        val s3West = byId["s3-west"]
        if (s3East == null || s3East.target != null || s3East.center.x < 700.0) {
            errs += "Station 3 s3-east failed opposed strait transit: center=${s3East?.center}, target=${s3East?.target}"
        }
        if (s3West == null || s3West.target != null || s3West.center.x > 270.0) {
            errs += "Station 3 s3-west failed opposed strait transit: center=${s3West?.center}, target=${s3West?.target}"
        }

        // 4. Station 4: All 6 tight-pack ships (一字/二字/丁字) escaped and arrived east (x >= 1620)
        for (id in listOf("s4-col-0", "s4-col-1", "s4-par-0", "s4-par-1", "s4-tbone-0", "s4-tbone-1")) {
            val u = byId[id]
            if (u == null || u.target != null || u.center.x < 1620.0) {
                errs += "Station 4 $id failed tight-pack escape & arrival: center=${u?.center}, target=${u?.target}"
            }
        }

        // 5. Station 5: Submarine started underwater, surfaced beneath packed warships, and all 4 vessels separated & arrived
        val f0Sub = first.units.firstOrNull { it.unitId == "s5-sub" }
        val s5Sub = byId["s5-sub"]
        if (f0Sub != null) {
            if (f0Sub.height > -7.5) {
                errs += "Station 5 submarine expected to start submerged (<= -7.5), got ${f0Sub.height}"
            }
            val surfacedBeneathFleet = seq.frames.any { f ->
                f.stepIndex in 1L..180L && (f.units.firstOrNull { it.unitId == "s5-sub" }?.height ?: -8.0) >= -0.5
            }
            if (!surfacedBeneathFleet) {
                errs += "Station 5 submarine failed to surface into surface contact layer within 180 ticks"
            }
            if (s5Sub == null || s5Sub.height < -0.5 || s5Sub.target != null || s5Sub.center.x < 920.0) {
                errs += "Station 5 submarine failed surface+transit: height=${s5Sub?.height}, center=${s5Sub?.center}, target=${s5Sub?.target}"
            }
        }
        for (id in listOf("s5-surf-0", "s5-surf-1", "s5-surf-2")) {
            val u = byId[id]
            if (u == null || u.target != null || u.center.x < 820.0) {
                errs += "Station 5 surface ship $id failed depenetration+transit: center=${u?.center}, target=${u?.target}"
            }
        }

        // 6. Station 6: Both slender land rigs completed canyon transit (including astern K-Turn retreat in dead-end pocket!)
        val kTurnAsternObserved = seq.frames.any { f ->
            f.stepIndex in 1L..280L && f.units.firstOrNull { it.unitId == "s6-rig-kturn" }?.let { u ->
                u.velocityVector.x > 0.05 && kotlin.math.abs(ScreenPlane.difference(u.heading, 270.0)) < 85.0
            } == true
        }
        if (!kTurnAsternObserved) {
            errs += "Station 6 s6-rig-kturn did not execute astern K-Turn retreat inside dead-end pocket"
        }
        for ((id, targetX) in listOf("s6-rig-kturn" to 1140.0, "s6-rig-arc" to 1220.0)) {
            val u = byId[id]
            if (u == null || u.target != null || u.center.x < targetX) {
                errs += "Station 6 land rig $id failed canyon K-turn/arc transit: center=${u?.center}, target=${u?.target}"
            }
        }

        // 7. Zero >2s stalls across the entire sequence
        val maxStalled = seq.frames.maxOfOrNull { it.stalledCount } ?: 0
        if (maxStalled > 0) {
            val worst = seq.frames.first { it.stalledCount == maxStalled }
            val stalledDetails = worst.units.filter { it.stalledHighlight }.joinToString("; ") { su ->
                val f0 = seq.frames.firstOrNull { it.stepIndex == 0L }?.units?.firstOrNull { it.unitId == su.unitId }
                val f60 = seq.frames.firstOrNull { it.stepIndex == 60L }?.units?.firstOrNull { it.unitId == su.unitId }
                "${su.unitId}(f0=${f0?.center}/rt=${f0?.route?.size}, f60=${f60?.center}/vel=${f60?.velocityVector}, now=${su.center}/hdg=${su.heading}/vel=${su.velocityVector}/disp=${su.windowDisplacement}/rt=${su.route})"
            }
            errs += "Expected 0 >2s stalls across slender-bay-canyon-stress, got maxStalled=$maxStalled at step=${worst.stepIndex} [$stalledDetails]"
        }

        // 8. Zero illegal inner rigid-core penetrations on the same contact layer after initial tight-pack/surfacing separation window (step >= 90)
        for (frame in seq.frames) {
            if (frame.stepIndex < 90L) continue
            val mobileUnits = frame.units.filter { u -> !u.unitId.startsWith("s1-reserve-") }
            for (i in 0 until mobileUnits.size) {
                val a = mobileUnits[i]
                if (a.unitId.startsWith("produced:") && a.center.y < 205.0) continue
                val aSubmerged = a.height < -1.5
                for (j in i + 1 until mobileUnits.size) {
                    val b = mobileUnits[j]
                    if (b.unitId.startsWith("produced:") && b.center.y < 205.0) continue
                    val bSubmerged = b.height < -1.5
                    if (aSubmerged != bSubmerged) continue
                    // Band isolation check: units in different bands are separated by > 40px walls, skip fast
                    if (kotlin.math.abs(a.center.y - b.center.y) > a.boundingRadius + b.boundingRadius + 4.0) continue
                    if (kotlin.math.abs(a.center.x - b.center.x) > a.boundingRadius + b.boundingRadius + 4.0) continue
                    val pen = hardCorePenetrationDepth(a, b)
                    val surfacingGrace = (a.unitId == "s5-sub" || b.unitId == "s5-sub") && frame.stepIndex < 220L
                    val limit = if (surfacingGrace) 3.5 else 0.5
                    if (pen > limit) {
                        errs += "Hard-core capsule penetration (${String.format("%.2f", pen)}px > ${limit}px) between ${a.unitId} and ${b.unitId} at step=${frame.stepIndex}"
                        return errs
                    }
                }
            }
        }
        return errs
    }

    private fun coreShape(unit: DiagnosticUnitPrimitive): MovementCollisionShape {
        val shape = unit.shape
        val canTurnInPlace = unit.unitId.startsWith("s1-fallback-ship-") ||
            unit.unitId.startsWith("produced:") ||
            unit.unitId.startsWith("s4-") ||
            unit.unitId.startsWith("s5-surf-")
        return when (shape) {
            is MovementCollisionShape.Circle -> MovementCollisionShape.Circle(shape.radius * com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE)
            is MovementCollisionShape.Rectangle -> if (canTurnInPlace) {
                MovementCollisionShape.Circle(shape.capRadius * com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE)
            } else {
                MovementCollisionShape.Rectangle(
                    shape.length * com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE,
                    shape.width * com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE,
                )
            }
        }
    }

    internal fun hardCorePenetrationDepth(a: DiagnosticUnitPrimitive, b: DiagnosticUnitPrimitive): Double =
        (-CapsuleGeometry.clearance(coreShape(a), a.center, a.heading, coreShape(b), b.center, b.heading)).coerceAtLeast(0.0)

    internal fun capsulePenetrationDepth(a: DiagnosticUnitPrimitive, b: DiagnosticUnitPrimitive): Double =
        (-CapsuleGeometry.clearance(a.shape, a.center, a.heading, b.shape, b.center, b.heading)).coerceAtLeast(0.0)
}
