package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.*
import kotlin.math.abs
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

class BuoyantPushTurretSyncAndCrossShoreBuildContractTest {

    @Test
    fun submarine_and_nautilus_surfacing_beneath_three_packed_warships_push_all_outside_capsule_bounds_and_slide_out_from_sea_factory() =
        WaterTestScene.withMap { map ->
            val img = tilesetImagePath("p001-ground")
            val warship = UnitDefinition(
                id = "warship",
                className = "CustomUnitMetadata",
                radius = 18.0,
                displayRadius = 18.0,
                totalFrames = 1,
                imagePath = img,
                imageScale = 1.0,
                movement = MovementProfile(
                    MovementType.WATER, 0.8, 0.03, 0.06, 1.4, 0.08,
                    slidingMode = false, ignoringBody = false, reverseSpeedPercentage = 0.55,
                    canTurnInPlace = false, linearThrottle = true,
                ),
                retainedUnconsumed = emptySet(),
                fogOfWarSightRange = 16,
                durability = DurabilityProfile(2000.0, null),
                mass = 6000.0,
                movementCollision = MovementCollisionShape.Rectangle(width = 26.0, length = 68.0),
            )
            val customSub = UnitDefinition(
                id = "testSub",
                className = "CustomUnitMetadata",
                radius = 16.0,
                displayRadius = 16.0,
                totalFrames = 1,
                imagePath = img,
                imageScale = 1.0,
                movement = MovementProfile(
                    MovementType.WATER, 0.9, 0.03, 0.08, 1.5, 0.08,
                    slidingMode = false, ignoringBody = false, reverseSpeedPercentage = 0.5,
                    submersible = SubmersibleMotionProfile(
                        surfaceHeight = 1.0,
                        submergedHeight = -8.0,
                        fastVerticalRate = 0.4,
                        fineVerticalRate = 0.1,
                        verticalAcceleration = 0.05,
                    ),
                ),
                retainedUnconsumed = emptySet(),
                fogOfWarSightRange = 16,
                durability = DurabilityProfile(800.0, null),
                mass = 2500.0,
                movementCollision = MovementCollisionShape.Rectangle(width = 20.0, length = 48.0),
            )

            // 1A. Parameterized submarine surfacing directly underneath 3 packed capsule warships (chain depenetration).
            run {
                val center = Position(600.0, 200.0)
                val scene = Scenario(
                    scenarioId = "sub-buoyant-3ships",
                    map = map,
                    unitDefinitions = mapOf(warship.id to warship, customSub.id to customSub),
                    players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
                    units = listOf(
                        UnitSpawn("sub", "p1", customSub.id, center, 0.0, height = -8.0),
                        UnitSpawn("w1", "p2", warship.id, Position(592.0, 200.0), 0.0, height = 0.0),
                        UnitSpawn("w2", "p1", warship.id, Position(619.0, 200.0), 0.0, height = 0.0),
                        UnitSpawn("w3", "p2", warship.id, Position(646.0, 200.0), 0.0, height = 0.0),
                    ),
                    coordinateModel = CoordinateModel("c", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                    timeModel = TimeModel("t", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                    movementContract = MovementContract(16.0, 4.0),
                    combatContract = CombatContract(42, -1, mapOf("sub" to 1L, "w1" to 2L, "w2" to 3L, "w3" to 4L), 5L),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(SubmarineDepthAction("surf", "p1", "sub", surface = true, world = ctx.world)))
                    var step = 0L
                    while (ctx.observe().units.single { it.unitId == "sub" }.submarine!!.underwater && step < 80L) {
                        ctx.advance(Step(step++, 1.0, "sim-tick"))
                    }
                    val obs = ctx.observe()
                    val subObs = obs.units.single { it.unitId == "sub" }
                    assertFalse(subObs.submarine!!.underwater, "Submarine must not be dive-locked beneath warships")
                    assertTrue(subObs.height > UnitLocomotion.SUBMERGED_DEPTH)
                    val surfaceUnits = obs.units
                    for (i in surfaceUnits.indices) {
                        for (j in i + 1 until surfaceUnits.size) {
                            val a = surfaceUnits[i]
                            val b = surfaceUnits[j]
                            val shapeA = scene.unitDefinitions.getValue(a.typeId).movementCollision
                            val shapeB = scene.unitDefinitions.getValue(b.typeId).movementCollision
                            assertFalse(
                                UnitContact.posesOverlap(shapeA, a.position, a.heading, shapeB, b.position, b.heading),
                                "Units ${a.unitId} (${a.position}) and ${b.unitId} (${b.position}) must have zero capsule overlap after surfacing",
                            )
                        }
                    }
                } finally {
                    ctx.close()
                }
            }

            // 1B. Submerged Nautilus converting to surface form directly underneath 3 packed warships.
            run {
                val nautilusDefs = NautilusScene.definitions("json")
                val center = Position(600.0, 200.0)
                val scene = NautilusScene.scenario(map, "json").copy(
                    unitDefinitions = nautilusDefs + (warship.id to warship),
                    units = listOf(
                        UnitSpawn("mother", "p1", "nautilusSubmarine", center, 90.0, height = -8.0),
                        UnitSpawn("w1", "p2", warship.id, Position(588.0, 200.0), 0.0, height = 0.0),
                        UnitSpawn("w2", "p1", warship.id, Position(616.0, 200.0), 0.0, height = 0.0),
                        UnitSpawn("w3", "p2", warship.id, Position(644.0, 200.0), 0.0, height = 0.0),
                    ),
                    combatContract = CombatContract(99, -1, mapOf("mother" to 8L, "w1" to 9L, "w2" to 10L, "w3" to 11L), 12L),
                )
                val ctx = NautilusScene.open(scene)
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("surface-now", "p1", "mother", "surface", ctx.world)))
                    ctx.advance(Step(0L, 1.0, "sim-tick"))
                    val obs = ctx.observe()
                    val mother = obs.units.single { it.unitId == "mother" }
                    assertEquals("nautilusSubmarineSurface", mother.typeId)
                    assertTrue(mother.height >= 0.0, "Converted surface Nautilus must enter surface layer immediately")
                    val all = obs.units
                    for (i in all.indices) {
                        for (j in i + 1 until all.size) {
                            val a = all[i]
                            val b = all[j]
                            val shapeA = scene.unitDefinitions.getValue(a.typeId).movementCollision
                            val shapeB = scene.unitDefinitions.getValue(b.typeId).movementCollision
                            assertFalse(
                                UnitContact.posesOverlap(shapeA, a.position, a.heading, shapeB, b.position, b.heading),
                                "Nautilus surfacing must push ${a.unitId} and ${b.unitId} outside hard collision bounds",
                            )
                        }
                    }
                } finally {
                    ctx.close()
                }
            }

            // 1C. Surfacing with capsule hull overlapping an immovable seaFactory slides the submarine to legal outer water.
            run {
                val seaBase = SeaFactoryScene.scenario(map)
                val seaFactory = seaBase.unitDefinitions.getValue("seaFactory")
                val factoryPos = ConstructionPlacement.snap(Position(600.0, 200.0), seaFactory.building?.anchor)
                val subOverlapPos = Position(factoryPos.x + 36.0, factoryPos.y)
                val scene = seaBase.copy(
                    scenarioId = "sub-under-seafactory",
                    unitDefinitions = seaBase.unitDefinitions + (customSub.id to customSub),
                    units = listOf(
                        UnitSpawn("sf", "p1", seaFactory.id, factoryPos, 0.0),
                        UnitSpawn("sub", "p1", customSub.id, subOverlapPos, 90.0, height = -8.0),
                    ),
                    combatContract = CombatContract(77, -1, mapOf("sf" to 1L, "sub" to 2L), 3L),
                )
                val init = SimulationContext.initialize(scene)
                val ctx = assertIs<InitResult.Accepted>(init, "Init failed: $init").context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(SubmarineDepthAction("surf-under-sf", "p1", "sub", surface = true, world = ctx.world)))
                    var step = 0L
                    repeat(80) {
                        ctx.advance(Step(step++, 1.0, "sim-tick"))
                    }
                    val sfObs = ctx.observe().units.single { it.unitId == "sf" }
                    val subObs = ctx.observe().units.single { it.unitId == "sub" }
                    assertEquals(factoryPos, sfObs.position, "Immovable seaFactory must never be pushed")
                    assertFalse(subObs.submarine!!.underwater, "Submarine must slide out and surface instead of locking underwater")
                    val bld = checkNotNull(seaFactory.building)
                    val fpCells = BuildingTerrain.footprint(map, factoryPos, bld.footprint, bld.anchor)
                    val waterWithBuilding = HullTerrainGrid.authoritative(map.withDynamicObstacles(fpCells), MovementType.WATER)
                    assertTrue(
                        UnitContact.poseFits(customSub.movementCollision, subObs.position, subObs.heading, waterWithBuilding),
                        "Surfaced submarine (${subObs.position}) must sit cleanly outside seaFactory footprint on legal water",
                    )
                } finally {
                    ctx.close()
                }
            }

            // 1D. Shore-flush seaFactory + HOVER surface Nautilus conversion slides onto WATER (never dry land),
            // and completely boxed-in reef pool prevents hard capsule overlap via clear-water slide or rollback.
            run {
                val nautilusDefs = NautilusScene.definitions("json")
                val seaBase = SeaFactoryScene.scenario(map)
                val seaFactory = seaBase.unitDefinitions.getValue("seaFactory")
                // In WaterTestScene map, find the exact West shoreline column where dry land meets water!
                val shoreWaterCol = (0 until map.widthTiles).first { c -> !map.waterBlocking.isBlocked(c, 8) }
                // Place seaFactory flush against the dry shore so West is dry land and East/South is legal water.
                val factoryPos = ConstructionPlacement.snap(
                    Position((shoreWaterCol + 1) * map.tileWidth.toDouble() + 10.0, 160.0),
                    seaFactory.building?.anchor,
                )
                // Center is outside [-30,+30] building cost (dy=-36), in water (dx=-18 -> shoreWaterCol), overlapping seaFactory AND 12px from dry land!
                val motherStart = Position(factoryPos.x - 18.0, factoryPos.y - 36.0)
                val scene = NautilusScene.scenario(map, "json").copy(
                    unitDefinitions = nautilusDefs + seaBase.unitDefinitions,
                    units = listOf(
                        UnitSpawn("sf_shore", "p1", seaFactory.id, factoryPos, 0.0),
                        UnitSpawn("mother_shore", "p1", "nautilusSubmarine", motherStart, 270.0, height = -8.0),
                    ),
                    combatContract = CombatContract(131, -1, mapOf("sf_shore" to 1L, "mother_shore" to 2L), 3L),
                )
                val ctx = NautilusScene.open(scene)
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("surf-shore", "p1", "mother_shore", "surface", ctx.world)))
                    ctx.advance(Step(0L, 1.0, "sim-tick"))
                    val mother = ctx.observe().units.single { it.unitId == "mother_shore" }
                    val bld = checkNotNull(seaFactory.building)
                    val fpCells = BuildingTerrain.footprint(map, factoryPos, bld.footprint, bld.anchor)
                    val waterGrid = HullTerrainGrid.authoritative(map.withDynamicObstacles(fpCells), MovementType.WATER)
                    val mShape = nautilusDefs.getValue(mother.typeId).movementCollision
                    assertTrue(
                        UnitContact.poseFits(mShape, mother.position, mother.heading, waterGrid),
                        "Nautilus converting under shore seaFactory must emerge on legal WATER (${mother.position}), never on dry land",
                    )
                } finally {
                    ctx.close()
                }
            }

            // 1E. Sealed tiny reef pool stuffed with an unmovable warship: surfacing submarine must NEVER ghost-overlap!
            run {
                val w = 20
                val h = 20
                // Tiny 3x4 water pocket at cols 9..11, rows 8..11 (60x80 px), completely surrounded by blocked land/reef!
                val waterBlocked = BooleanArray(w * h) { idx ->
                    val c = idx % w
                    val r = idx / w
                    !(c in 9..11 && r in 8..11)
                }
                val sealedMap = ScenarioCatalog.proceduralWaterMap(w, h, waterBlocked)
                val pocketCenter = Position(210.0, 200.0)
                val scene = Scenario(
                    scenarioId = "sealed-reef-pocket",
                    map = sealedMap,
                    unitDefinitions = mapOf(warship.id to warship, customSub.id to customSub),
                    players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
                    units = listOf(
                        UnitSpawn("sub_trapped", "p1", customSub.id, pocketCenter, 0.0, height = -8.0),
                        UnitSpawn("ship_plug", "p2", warship.id, pocketCenter, 0.0, height = 0.0),
                    ),
                    coordinateModel = CoordinateModel("c", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                    timeModel = TimeModel("t", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                    movementContract = MovementContract(16.0, 4.0),
                    combatContract = CombatContract(55, -1, mapOf("sub_trapped" to 1L, "ship_plug" to 2L), 3L),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                try {
                    assertIs<ActionResult.Accepted>(ctx.submit(SubmarineDepthAction("surf-sealed", "p1", "sub_trapped", surface = true, world = ctx.world)))
                    var step = 0L
                    repeat(40) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
                    val obs = ctx.observe()
                    val subObs = obs.units.single { it.unitId == "sub_trapped" }
                    val shipObs = obs.units.single { it.unitId == "ship_plug" }
                    if (!subObs.submarine!!.underwater) {
                        assertFalse(
                            UnitContact.posesOverlap(
                                customSub.movementCollision, subObs.position, subObs.heading,
                                warship.movementCollision, shipObs.position, shipObs.heading,
                            ),
                            "If surfaced, submarine must have zero hard overlap with boxed-in ship",
                        )
                    } else {
                        assertTrue(subObs.height <= UnitLocomotion.SUBMERGED_DEPTH, "When pocket is 100% sealed, submarine must remain safely submerged without surface ghost overlap")
                    }
                } finally {
                    ctx.close()
                }
            }
        }

    @Test
    fun tank_chassis_turns_preserve_relative_turret_angle_including_clamped_capsule_turns_and_return_smoothly_to_idleDir_after_combat_hold() {
        val base = TurretTestContent.scenario(Position(240.0, 240.0))
        val rawTank = base.unitDefinitions.getValue("c_tank")
        val tankCombat = checkNotNull(rawTank.combat)
        assertTrue(tankCombat.rotateWithBody, "Loaded ordinary tank must default to rotateWithBody == true")
        val targetDef = TurretTestContent.variant(
            rawTank,
            id = "fragileTarget",
            radius = 10.0,
            combat = null,
            durability = DurabilityProfile(160.0, tankCombat.deadImagePath),
            movement = rawTank.movement.copy(moveSpeed = 0.0, moveAccelerationSpeed = 0.0, moveDecelerationSpeed = 0.0, maxTurnSpeed = 0.0),
        )
        val offsetTurretWeapon = NamedWeaponDefinition(
            name = "main",
            projectileName = "shell",
            projectile = tankCombat.projectile.copy(directDamage = 40.0),
            mount = TurretMount(),
            shootDelay = 20.0,
            turretSize = 10.0,
            turnSpeed = 3.5,
            turnAcceleration = 0.0,
            imagePath = tankCombat.turretImagePath,
            imageScale = 1.0,
            idleDirection = 30.0,
        )
        val offsetTank = UnitDefinition(
            id = "offset_tank",
            className = "CustomUnitMetadata",
            radius = rawTank.radius,
            displayRadius = rawTank.displayRadius,
            totalFrames = rawTank.totalFrames,
            imagePath = rawTank.imagePath,
            imageScale = 1.0,
            movement = rawTank.movement,
            retainedUnconsumed = rawTank.retainedUnconsumed,
            fogOfWarSightRange = rawTank.fogOfWarSightRange,
            combat = tankCombat.copy(
                turretTurnSpeed = 3.5,
                turretTurnAcceleration = 0.0,
                namedWeapons = WeaponCatalog(listOf(offsetTurretWeapon)),
                rotateWithBody = true,
            ),
            durability = rawTank.durability,
            build = rawTank.build,
            mass = rawTank.mass,
        )
        // Also test a `reverseSpeedPercentage == 0.0, canTurnInPlace == true` LAND capsule vehicle wedged against map border!
        val capsuleLandTank = UnitDefinition(
            id = "capsule_land_tank",
            className = "CustomUnitMetadata",
            radius = 12.0,
            displayRadius = 12.0,
            totalFrames = rawTank.totalFrames,
            imagePath = rawTank.imagePath,
            imageScale = 1.0,
            movement = rawTank.movement.copy(reverseSpeedPercentage = 0.0, canTurnInPlace = true),
            retainedUnconsumed = rawTank.retainedUnconsumed,
            fogOfWarSightRange = rawTank.fogOfWarSightRange,
            combat = tankCombat.copy(attackRange = 60.0, rotateWithBody = true),
            durability = rawTank.durability,
            build = rawTank.build,
            movementCollision = MovementCollisionShape.Rectangle(width = 16.0, length = 44.0),
            mass = rawTank.mass,
        )
        val scene = base.copy(
            unitDefinitions = base.unitDefinitions + mapOf(
                targetDef.id to targetDef,
                offsetTank.id to offsetTank,
                capsuleLandTank.id to capsuleLandTank,
            ),
            players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
            units = listOf(
                UnitSpawn("tank1", "p1", rawTank.id, Position(160.0, 260.0), 180.0),
                UnitSpawn("tank2", "p1", offsetTank.id, Position(210.0, 260.0), 180.0),
                // Spawn capsuleLandTank parallel to and flush against the top map border (y=9.0, width/2=8.0, length/2=22.0)
                // so turning South (180°) causes its stern to hit y=0 and triggers Phase 3 heading clamping!
                UnitSpawn("cap_wall", "p1", capsuleLandTank.id, Position(80.0, 9.0), 90.0),
                // Enemy at (395, 175): 222px from (210, 120) (> tank range ~130px during North leg), ~55px due South when both tanks reach x=380..410!
                UnitSpawn("enemy", "p2", targetDef.id, Position(395.0, 175.0), 0.0),
            ),
            combatContract = CombatContract(2026, -1, mapOf("tank1" to 1L, "tank2" to 2L, "cap_wall" to 3L, "enemy" to 4L), 5L),
        )
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init, "Init failed: $init").context
        try {
            var step = 0L
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("north-1", "p1", "tank1", Position(160.0, 120.0), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("north-2", "p1", "tank2", Position(210.0, 120.0), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("wall-turn", "p1", "cap_wall", Position(80.0, 220.0), ctx.world)))
            repeat(95) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                val t1 = obs.units.single { it.unitId == "tank1" }
                val t2 = obs.units.single { it.unitId == "tank2" }
                val cap = obs.units.single { it.unitId == "cap_wall" }
                assertTrue(
                    abs(ScreenPlane.difference(t1.heading, t1.turretHeading)) < 1e-4,
                    "Ordinary tank turret (${t1.turretHeading}) must track chassis heading (${t1.heading}) within 1e-4",
                )
                assertTrue(
                    abs(ScreenPlane.difference(ScreenPlane.normalize(t2.heading + 30.0), t2.turretHeading)) < 1e-4,
                    "Named turret with idleDir=30 (${t2.turretHeading}) must track chassis heading+30 (${t2.heading})",
                )
                assertTrue(
                    abs(ScreenPlane.difference(cap.heading, cap.turretHeading)) < 1e-4,
                    "Clamped reverseSpeedPercentage=0 LAND capsule turret (${cap.turretHeading}) must never drift from body heading (${cap.heading})",
                )
            }
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("east-1", "p1", "tank1", Position(410.0, 120.0), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("east-2", "p1", "tank2", Position(440.0, 120.0), ctx.world)))
            while (ctx.observe().units.any { it.unitId == "enemy" && it.alive } && step < 450L) {
                ctx.advance(Step(step++, 1.0, "sim-tick"))
            }
            assertFalse(ctx.observe().units.any { it.unitId == "enemy" && it.alive }, "Enemy target must be destroyed")
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("halt-1", "p1", "tank1", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("halt-2", "p1", "tank2", ctx.world)))
            repeat(25) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
            // Advisory #3: During the 70-tick idleHold window (at tick 25 after target death), both turrets must still hold sideways combat aim!
            val holdObs = ctx.observe()
            val t1DuringHold = holdObs.units.single { it.unitId == "tank1" }
            val t2DuringHold = holdObs.units.single { it.unitId == "tank2" }
            assertTrue(
                abs(ScreenPlane.difference(t1DuringHold.heading, t1DuringHold.turretHeading)) > 15.0,
                "During 70-tick idleHold window, tank1 turret (${t1DuringHold.turretHeading}) must hold sideways deflection from body (${t1DuringHold.heading})",
            )
            assertTrue(
                abs(ScreenPlane.difference(ScreenPlane.normalize(t2DuringHold.heading + 30.0), t2DuringHold.turretHeading)) > 10.0,
                "During 70-tick idleHold window, tank2 turret (${t2DuringHold.turretHeading}) must hold sideways deflection from heading+30 (${t2DuringHold.heading})",
            )
            repeat(130) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
            val finalObs = ctx.observe()
            val t1Final = finalObs.units.single { it.unitId == "tank1" }
            val t2Final = finalObs.units.single { it.unitId == "tank2" }
            assertTrue(
                abs(ScreenPlane.difference(t1Final.heading, t1Final.turretHeading)) < 0.05,
                "Ordinary tank turret (${t1Final.turretHeading}) must smoothly return to chassis heading (${t1Final.heading}) after idleHold",
            )
            assertTrue(
                abs(ScreenPlane.difference(ScreenPlane.normalize(t2Final.heading + 30.0), t2Final.turretHeading)) < 0.05,
                "Named tank turret (${t2Final.turretHeading}) must smoothly return to heading + idleDir (${ScreenPlane.normalize(t2Final.heading + 30.0)})",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun small_rock_tmx_cells_allow_direct_land_passage_and_building_placement_and_shore_builder_places_sea_factory_across_axis_and_diagonal_jagged_coasts() {
        val image = tilesetImagePath("p001-ground").toString().replace("&", "&amp;")
        // Map 30x26 (tile 20x20 -> 600x520 world):
        // - Upper coast (rows 0..10): cols 0..13 = land (with cols 6..8 = small-rock), cols 14..15 rows 7..8 = axis cape, cols 14..29 = water
        // - Lower coast (rows 11..25): demonstrates exact diagonal-cape adversarial geometry:
        //   Builder starts at (50, 360) (col 2, row 18) separated by a wide bay (cols 5..29, rows 13..25 = water),
        //   and MUST walk North-East along a curved isthmus to a diagonal NW cape at cols 9..10, rows 11..12 (x=180..220, y=220..260)
        //   to build a 4x4 seaFactory centered at (340, 380) (footprint [300, 380]x[340, 420]):
        //   Notice distance from cape (208, 248) to top-left corner (300, 340) = sqrt(92^2 + 92^2) = 130.1 <= 195.0,
        //   or even further out at (350, 390) (snapped center (340, 380) or (360, 400): footprint [320, 400]x[360, 440],
        //   distance from (208, 248) to corner (320, 360) = sqrt(112^2 + 112^2) = 158.4 <= 195.0, while distance to center (360, 400) = 214.96)!
        //   Even tighter: place seaFactory at (380, 400) (4x4 footprint [340, 420]x[360, 440]):
        //   From cape tip (205, 225) (col 10, row 11):
        //   - distance to top-left corner (340, 360) = sqrt(135^2 + 135^2) = 190.92 <= 195.0!
        //   - distance to center (380, 400) = sqrt(175^2 + 175^2) = 247.49 > 195.0 + 40.0 = 235.0!!
        val rowsCsv = (0 until 26).joinToString(",\n") { r ->
            (0 until 30).joinToString(",") { c ->
                when {
                    r <= 9 && c in 6..8 -> "2" // small-rock band
                    r <= 9 && c <= 13 -> "1"
                    r in 7..8 && c in 14..15 -> "1" // upper axis cape
                    r in 10..25 && c <= 4 -> "1" // western shore corridor from (50, 390) up to row 10
                    r == 10 && c <= 11 -> "1" // diagonal NW cape tip at col 11, row 10 (x<=240, y<=220: dist(226,212 -> corner(340,360))=186.8<=195, dist->clamped(340,390)=211.4>195, dist->center(370,390)=229.0>225!)
                    else -> "3" // ocean water
                }
            }
        }
        var loadedMap: MapDefinition? = null
        var diagnostics: List<String> = emptyList()
        withMap(
            """<map orientation="orthogonal" renderorder="right-down" width="30" height="26" tilewidth="20" tileheight="20">
                <tileset firstgid="1" name="coast-small-rock" tilewidth="20" tileheight="20">
                  <image source="$image" width="100" height="160"/>
                  <tile id="1"><properties><property name="small-rock" value=""/></properties></tile>
                  <tile id="2"><properties><property name="water" value=""/></properties></tile>
                </tileset>
                <layer name="Ground" width="30" height="26"><data encoding="csv">$rowsCsv</data></layer>
            </map>""",
        ) { path ->
            val res = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(path)).value
            loadedMap = res
            diagnostics = res.ignoredDiagnostics
        }
        val map = checkNotNull(loadedMap)
        assertTrue(diagnostics.none { "small-rock" in it }, "small-rock must be recognized without unknown-property diagnostics: $diagnostics")
        for (r in 0..9) {
            for (c in 6..8) {
                assertFalse(map.blocking.isBlocked(c, r), "small-rock cell ($c,$r) must not block LAND movement")
                assertFalse(map.isFoundationBlocked(c, r, MovementType.LAND), "small-rock cell ($c,$r) must allow LAND building placement")
            }
        }

        val root = ReadOnlyTestContentPacks.publicFixturesRoot().resolve("build-economy/factory/units")
        val rawBuilder = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("builder", root.resolve("builder.properties"))).value
        val landFactory = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("factory", root.resolve("landFactory.properties"))).value
        val seaBase = SeaFactoryScene.scenario(map)
        val seaFactory = seaBase.unitDefinitions.getValue("seaFactory")
        val builder = UnitDefinition(
            id = rawBuilder.id,
            className = rawBuilder.className,
            radius = rawBuilder.radius,
            displayRadius = rawBuilder.displayRadius,
            totalFrames = rawBuilder.totalFrames,
            imagePath = rawBuilder.imagePath,
            imageScale = rawBuilder.imageScale,
            movement = rawBuilder.movement,
            retainedUnconsumed = rawBuilder.retainedUnconsumed,
            fogOfWarSightRange = rawBuilder.fogOfWarSightRange,
            durability = rawBuilder.durability,
            build = rawBuilder.build,
            builder = BuilderProfile(
                buildingTypeIds = listOf(landFactory.id, seaFactory.id),
                range = 85f,
                preparation = 30f,
            ),
            mass = rawBuilder.mass,
        )
        val allDefs = LinkedHashMap(seaBase.unitDefinitions).apply {
            put(landFactory.id, landFactory)
            put(builder.id, builder)
            put("c_tank", TurretTestContent.scenario(Position(100.0, 100.0)).unitDefinitions.getValue("c_tank"))
        }
        val scene = Scenario(
            scenarioId = "small-rock-and-cross-shore-build",
            map = map,
            unitDefinitions = allDefs,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            units = listOf(
                UnitSpawn("b_rock", "p1", builder.id, Position(60.0, 80.0), 90.0),
                UnitSpawn("b_shore", "p1", builder.id, Position(190.0, 160.0), 90.0),
                UnitSpawn("b_diag_cape", "p1", builder.id, Position(50.0, 390.0), 90.0),
            ),
            coordinateModel = CoordinateModel("c", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("t", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(101, -1, mapOf("b_rock" to 1L, "b_shore" to 2L, "b_diag_cape" to 3L), 4L),
            economyContract = EconomyContract(mapOf("p1" to 30000L, "p2" to 0L)),
        )
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init, "Init failed: $init").context
        try {
            assertIs<ActionResult.Accepted>(
                ctx.submit(BuildAction("build-on-rock", "p1", "b_rock", landFactory.id, Position(150.0, 80.0), "1".repeat(32), ctx.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(BuildAction("build-sea-factory", "p1", "b_shore", seaFactory.id, Position(380.0, 160.0), "2".repeat(32), ctx.world)),
            )
            // 3x3 seaFactory at (350, 340) -> center distance to cape tip (226, 212) is 178.2 <= 195.0 (85 + 110 waterBonus),
            // verifying diagonal cross-shore reachability without the removed outer-footprint-edge range double-extension.
            assertIs<ActionResult.Accepted>(
                ctx.submit(BuildAction("build-diag-cape", "p1", "b_diag_cape", seaFactory.id, Position(350.0, 340.0), "3".repeat(32), ctx.world)),
            )
            var step = 0L
            val allEvents = mutableListOf<Event>()
            while (step < 3200L) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                allEvents += obs.events
                val lf = obs.units.find { it.typeId == landFactory.id }
                val sfs = obs.units.filter { it.typeId == seaFactory.id }
                if (lf != null && lf.constructionProgress >= 1f &&
                    sfs.size == 2 && sfs.all { it.constructionProgress >= 1f }
                ) break
            }
            assertTrue(allEvents.none { it.kind == "path-unreachable" }, "Cross-shore builders must never hit false path-unreachable: $allEvents")
            val finalUnits = ctx.observe().units
            val lfDone = assertNotNull(finalUnits.find { it.typeId == landFactory.id }, "landFactory must be placed on small-rock tiles")
            val sfsDone = finalUnits.filter { it.typeId == seaFactory.id }
            assertEquals(2, sfsDone.size, "Both axis-cape and diagonal-cape seaFactories must be placed and built")
            assertEquals(1f, lfDone.constructionProgress)
            assertTrue(sfsDone.all { it.constructionProgress == 1f })
            for (workerId in listOf("b_shore", "b_diag_cape")) {
                val wUnit = finalUnits.single { it.unitId == workerId }
                val wc = MapBounds.cell(wUnit.position.x, map.tileWidth, map.widthTiles)
                val wr = MapBounds.cell(wUnit.position.y, map.tileHeight, map.heightTiles)
                assertFalse(map.isLiquid(wc, wr), "Land builder $workerId must remain on dry shore while constructing seaFactory")
            }
            // Verify center-based seaFactory reach cap: a builder standing > 195px from seaFactory center must move closer before building.
            val farPos = Position(120.0, 160.0)
            val farScene = scene.copy(
                scenarioId = "sea-factory-center-range-cap",
                units = listOf(UnitSpawn("b_far", "p1", builder.id, farPos, 90.0)),
                combatContract = CombatContract(102, -1, mapOf("b_far" to 1L), 2L),
            )
            val farCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(farScene)).context
            try {
                val seaTarget = Position(380.0, 160.0) // 260px from b_far (> 195px center range, < 285px old outer-edge range)
                assertIs<ActionResult.Accepted>(
                    farCtx.submit(BuildAction("build-far-sea", "p1", "b_far", seaFactory.id, seaTarget, "4".repeat(32), farCtx.world)),
                )
                // After 10 ticks the builder is still > 230px away from center and MUST NOT have started building yet.
                var obsAfter10 = farCtx.observe()
                repeat(10) { idx -> obsAfter10 = farCtx.advance(Step(idx.toLong(), 1.0, "sim-tick")) }
                assertTrue(
                    obsAfter10.units.none { it.typeId == seaFactory.id },
                    "Builder > 195px from seaFactory center must walk closer rather than starting build at 260px",
                )
                val bAfter10 = obsAfter10.units.single { it.unitId == "b_far" }
                assertTrue(bAfter10.position.x > farPos.x + 1.0, "Builder must advance toward seaFactory center")
                // Walking up to dry shore brings builder within 195px of seaTarget so placement succeeds.
                var built = false
                for (s in 10L until 1800L) {
                    val obs = farCtx.advance(Step(s, 1.0, "sim-tick"))
                    val sf = obs.units.find { it.typeId == seaFactory.id }
                    if (sf != null) {
                        val bNow = obs.units.single { it.unitId == "b_far" }
                        val dist = kotlin.math.hypot(sf.position.x - bNow.position.x, sf.position.y - bNow.position.y)
                        assertTrue(dist <= 200.0, "seaFactory must only start building once builder is within 195px center reach (actual=$dist)")
                        if (sf.constructionProgress >= 1f) {
                            built = true
                            break
                        }
                    }
                }
                assertTrue(built, "Builder must finish seaFactory once within 195px center reach")
            } finally {
                farCtx.close()
            }
        } finally {
            ctx.close()
        }
    }
}
