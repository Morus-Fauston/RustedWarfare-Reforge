package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.DEFAULT_HARD_CORE_SCALE
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AttackAction
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Contract and physical invariant verification suite for `ENG-P027-004` (`ADR-024 §2.2` / Spec §4.2 & §5.2):
 * 1. Declarative `hardCoreScale` and `strictExteriorWall` content loading, validation & pairwise rigid-core shapes;
 * 2. Three-tier progressive soft contact envelope (`SoftContactEnvelope`) stiffness, damping, narrow-throat & settling dead-zones;
 * 3. Invariant `I-1` (100% hard terrain zero penetration): 0-margin cliff-edge doorway-blocked factory spawns + narrow-canyon high-pressure head-on clash;
 * 4. Invariant `I-2` (0 rigid-core overlap + observable terminal stillness + weapon-range stop + `strictExteriorWall` 0 exterior intrusion);
 * 5. Non-locking heading rotation for `canTurnInPlace = true` capsule units inside strong-soft shell compression.
 */
class EngP027004ThreeTierSoftContactTest {

    private fun makeMap(w: Int, h: Int, blocked: Set<Pair<Int, Int>>): MapDefinition {
        val arr = BooleanArray(w * h)
        for ((x, y) in blocked) {
            if (x in 0 until w && y in 0 until h) arr[y * w + x] = true
        }
        return MapDefinition(w, h, 20, 20, emptyList(), IntArray(w * h), BlockingGrid(w, h, arr))
    }

    private fun builtInDefs(): Map<String, UnitDefinition> =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    private fun cloneDef(
        base: UnitDefinition,
        id: String = base.id,
        shape: MovementCollisionShape = base.movementCollision,
        canTurnInPlace: Boolean = base.movement.canTurnInPlace,
        hardCoreScale: Double? = base.movement.hardCoreScale,
        strictExteriorWall: Boolean = base.movement.strictExteriorWall,
        mass: Double? = base.mass ?: 3000.0,
    ): UnitDefinition = UnitDefinition(
        id = id,
        className = base.className,
        radius = shape.boundingRadius,
        displayRadius = base.displayRadius,
        totalFrames = base.totalFrames,
        imagePath = base.imagePath,
        imageScale = base.imageScale,
        movement = base.movement.copy(
            canTurnInPlace = canTurnInPlace,
            hardCoreScale = hardCoreScale,
            strictExteriorWall = strictExteriorWall,
        ),
        retainedUnconsumed = base.retainedUnconsumed,
        fogOfWarSightRange = base.fogOfWarSightRange,
        combat = base.combat,
        durability = base.durability,
        building = base.building,
        production = base.production,
        build = base.build,
        movementCollision = shape,
        mass = mass,
    )

    @Test
    fun content_model_parses_and_validates_hard_core_scale_and_strict_exterior_wall() {
        val defs = builtInDefs()
        val tank = defs.getValue("c_tank")
        assertEquals(DEFAULT_HARD_CORE_SCALE, tank.effectiveHardCoreScale, 1e-12)
        assertEquals(false, tank.strictExteriorWall)

        // Circle -> shrunk circle; in-place capsule -> rotation-invariant inscribed circle;
        // non-in-place capsule -> shrunk capsule; strictExteriorWall -> 100% pair degradation.
        val softCircle = cloneDef(tank, id = "soft-c", shape = MovementCollisionShape.Circle(10.0), hardCoreScale = 0.70)
        assertEquals(MovementCollisionShape.Circle(7.0), softCircle.hardCoreCollision)

        val inPlaceCap = cloneDef(
            tank, id = "cap-inplace", shape = MovementCollisionShape.Capsule(32.0, 16.0),
            canTurnInPlace = true, hardCoreScale = 0.75,
        )
        assertEquals(MovementCollisionShape.Circle(6.0), inPlaceCap.hardCoreCollision)

        val shipCap = cloneDef(
            tank, id = "cap-ship", shape = MovementCollisionShape.Capsule(60.0, 20.0),
            canTurnInPlace = false, hardCoreScale = 0.70,
        )
        assertEquals(MovementCollisionShape.Capsule(42.0, 14.0), shipCap.hardCoreCollision)

        val strictWall = cloneDef(
            tank, id = "strict-rv", shape = MovementCollisionShape.Capsule(40.0, 20.0),
            canTurnInPlace = false, hardCoreScale = 0.65, strictExteriorWall = true,
        )
        assertEquals(1.0, strictWall.effectiveHardCoreScale, 1e-12)
        assertEquals(strictWall.movementCollision, strictWall.hardCoreCollision)
        // Asymmetric degradation: when EITHER unit declares strictExteriorWall = true, BOTH use 100% movementCollision!
        assertEquals(softCircle.movementCollision, softCircle.pairHardCoreShape(strictWall))
        assertEquals(strictWall.movementCollision, strictWall.pairHardCoreShape(softCircle))
        assertEquals(softCircle.hardCoreCollision, softCircle.pairHardCoreShape(inPlaceCap))

        // Structured JSON content loader validation (valid + invalid hardCoreScale / strictExteriorWall)
        val tmpDir = Files.createTempDirectory("eng-p027-004-content")
        try {
            val img = tmpDir.resolve("body.png")
            val bi = java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            bi.setRGB(0, 0, -1)
            javax.imageio.ImageIO.write(bi, "png", img.toFile())
            fun writeUnit(name: String, extraMovementJson: String): java.nio.file.Path {
                val p = tmpDir.resolve("$name.json")
                Files.writeString(
                    p,
                    """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "name": "$name", "class": "CustomUnitMetadata", "price": 100, "maxHp": 100, "mass": 3000, "radius": 10, "displayRadius": 10, "buildSpeed": 0.01, "fogOfWarSightRange": 15 },
                      "graphics": { "image": "body.png", "total_frames": 1 },
                      "movement": {
                        "movementType": "LAND", "moveSpeed": 1.2, "moveAccelerationSpeed": 0.1,
                        "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 4.0, "turnAcceleration": 0.5,
                        "collisionShape": "capsule", "collisionLength": 30, "collisionWidth": 16
                        $extraMovementJson
                      }
                    }
                    """.trimIndent(),
                )
                return p
            }
            val ok = ContentLoader.loadCoreUnit(writeUnit("valid_soft", """, "hardCoreScale": 0.72, "strictExteriorWall": false"""))
            assertTrue(ok is ContentResult.Success, "Expected valid_soft Success, got: $ok")
            val okDef = ok.value
            assertEquals(0.72, okDef.effectiveHardCoreScale, 1e-12)
            assertEquals(false, okDef.strictExteriorWall)

            val okStrict = ContentLoader.loadCoreUnit(writeUnit("valid_strict", """, "strictExteriorWall": true"""))
            assertTrue(okStrict is ContentResult.Success, "Expected valid_strict Success, got: $okStrict")
            assertEquals(true, okStrict.value.strictExteriorWall)
            assertEquals(1.0, okStrict.value.effectiveHardCoreScale, 1e-12)

            val badScaleHi = ContentLoader.loadCoreUnit(writeUnit("bad_hi", """, "hardCoreScale": 1.25"""))
            assertIs<ContentResult.Failure>(badScaleHi)
            val badScaleZero = ContentLoader.loadCoreUnit(writeUnit("bad_zero", """, "hardCoreScale": 0.0"""))
            assertIs<ContentResult.Failure>(badScaleZero)
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun soft_contact_envelope_three_tier_stiffness_damping_and_dead_zones() {
        val scratch = LocomotionModule.Scratch()
        fun eval(
            clearance: Double,
            pairStrict: Boolean = false,
            ownVx: Double = 0.0,
            localClearanceWorld: Double = 200.0,
            terminalDockingWeight: Double = 0.0,
            clusterPerimeterPeer: Boolean = false,
        ) {
            scratch.sepX = 0.0; scratch.sepY = 0.0
            scratch.strongSepX = 0.0; scratch.strongSepY = 0.0
            SoftContactEnvelope.accumulatePairIntoScratch(
                surfaceClearance = clearance,
                awayX = 1.0, awayY = 0.0,
                pairStrict = pairStrict,
                selfCapR = 10.0, peerCapR = 10.0,
                selfCoreScale = 0.70, peerCoreScale = 0.70,
                ownVx = ownVx, ownVy = 0.0,
                peerVx = 0.0, peerVy = 0.0,
                maximumSpeed = 2.0, ownWeight = 0.5,
                localClearanceWorld = localClearanceWorld,
                selfHalfWidth = 10.0,
                leftWallClear = 100.0, rightWallClear = 100.0,
                desiredDirX = 1.0, desiredDirY = 0.0,
                rightVecX = 0.0, rightVecY = 1.0,
                sameFlow = false, corridorOpenness = 1.0, pairOpenness = 1.0,
                clusterPerimeterPeer = clusterPerimeterPeer,
                terminalDockingWeight = terminalDockingWeight,
                dockingFade = 1.0, clusterOutwardSign = 1.0, pairCanPass = true,
                scratch = scratch,
            )
        }

        // Tier 3 (d >= dBreath = 0.25 * 20 = 5.0): zero repulsion
        eval(clearance = 5.5)
        assertEquals(0.0, scratch.sepX, 1e-12)
        assertEquals(0.0, scratch.strongSepX, 1e-12)

        // Tier 2 (0 <= d < 5.0): positive weak-soft in open field, 0 in narrow throat (< 1.25x width) & settling dead zone
        eval(clearance = 2.0, localClearanceWorld = 200.0)
        val openWeak = scratch.sepX
        assertTrue(openWeak > 0.0, "Expected positive weak-soft breathing force in open field")
        assertEquals(0.0, scratch.strongSepX, 1e-12)

        eval(clearance = 2.0, localClearanceWorld = 28.0) // 1.4x width (< 1.6x -> attenuated)
        assertTrue(scratch.sepX in 0.0001..openWeak * 0.9, "Expected narrow-throat attenuation at 1.4x width")

        eval(clearance = 2.0, localClearanceWorld = 24.0) // 1.2x width (<= 1.25x -> 0)
        assertEquals(0.0, scratch.sepX, 1e-12)

        eval(clearance = 2.0, terminalDockingWeight = 0.5) // terminal settling dead zone -> 0
        assertEquals(0.0, scratch.sepX, 1e-12)

        // Tier 1 (d < 0): strong-soft rebound increases with depth & relative normal closing damping, clamped <= maxSpeed
        eval(clearance = -1.5, ownVx = 0.0)
        val shallowRebound = scratch.strongSepX
        eval(clearance = -4.0, ownVx = 0.0)
        val deepRebound = scratch.strongSepX
        eval(clearance = -1.5, ownVx = -1.8) // approaching peer along -awayX -> extra normal damping
        val dampedRebound = scratch.strongSepX
        assertTrue(shallowRebound > 0.0)
        assertTrue(deepRebound > shallowRebound, "Strong-soft rebound must increase with compression depth")
        assertTrue(dampedRebound > shallowRebound, "Closing normal velocity must add damping")
        assertTrue(deepRebound <= 2.0 + 1e-9 && dampedRebound <= 2.0 + 1e-9, "Rebound must clamp <= maxSpeed")

        // Asymmetric strictExteriorWall collapses strong-soft shell to 0
        eval(clearance = -2.0, pairStrict = true)
        assertEquals(0.0, scratch.strongSepX, 1e-12)
    }

    @Test
    fun invariant_i1_hard_terrain_zero_penetration_under_cliff_doorway_spawns_and_narrow_canyon_clash() {
        val defs = builtInDefs()
        val tank = defs.getValue("c_tank")
        val factory = defs.getValue("landFactory")

        // 1. Cliff-edge 0-tile-margin factory with enemy tank blocking doorway while producing 4 tanks
        val w = 20
        val h = 16
        val blocked = HashSet<Pair<Int, Int>>()
        for (x in 0 until w) {
            blocked += x to 0
            blocked += x to (h - 1)
            // Cliff directly below factory doorway (row 9 blocked except narrow 2-tile chute at x=9..10)
            if (x !in 9..10) blocked += x to 9
            blocked += x to 11
        }
        val map = makeMap(w, h, blocked)
        val landGrid = HullTerrainGrid.authoritative(map, MovementType.LAND)
        val players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL))
        val scenario = ScenarioCatalog.baseScenario(
            id = "eng-p027-004-i1-cliff-factory",
            map = map,
            definitions = defs,
            units = listOf(
                UnitSpawn("fac", "p1", "landFactory", Position(190.0, 100.0), 0.0),
                // Enemy tanks parked right in front of factory doorway above the cliff chute (row 9 = y 180)
                UnitSpawn("blocker-1", "p2", "c_tank", Position(178.0, 165.0), 0.0),
                UnitSpawn("blocker-2", "p2", "c_tank", Position(206.0, 165.0), 0.0),
            ),
            worldSeed = 20270041L,
            players = players,
        )
        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted, "Expected cliff-factory scenario Accepted, got: $init")
        val ctx = init.context
        try {
            repeat(3) { i ->
                val nonce = "0000000000000000000000000000000$i"
                val res = ctx.submit(ProduceAction("prod-$i", "p1", "fac", "c_tank", nonce, ctx.world))
                assertTrue(res is ActionResult.Accepted, "ProduceAction failed: $res")
            }
            for (s in 0 until 420) {
                val obs = ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                for (u in obs.units) {
                    if (!u.alive || u.typeId == "landFactory") continue
                    val terrainShape = checkNotNull(UnitLocomotion.terrainHull(tank, MovementType.LAND, map.tileWidth, map.tileHeight))
                    assertTrue(
                        UnitContact.poseFits(terrainShape, u.position, u.heading, landGrid),
                        "I-1 violation at step $s for ${u.unitId} at ${u.position}",
                    )
                }
            }
        } finally {
            ctx.close()
        }

        // 2. Narrow 2-tile canyon high-pressure 10v10 head-on clash
        val cw = 28
        val ch = 12
        val canyonBlocked = HashSet<Pair<Int, Int>>()
        for (x in 0 until cw) {
            for (y in 0 until ch) {
                if (x in 10..17 && y !in 5..6) canyonBlocked += x to y
            }
        }
        val canyonMap = makeMap(cw, ch, canyonBlocked)
        val canyonGrid = HullTerrainGrid.authoritative(canyonMap, MovementType.LAND)
        val spawns = mutableListOf<UnitSpawn>()
        for (i in 0 until 10) {
            spawns += UnitSpawn("west-$i", "p1", "c_tank", Position(80.0 + (i % 5) * 24.0, 80.0 + (i / 5) * 28.0), 90.0)
            spawns += UnitSpawn("east-$i", "p2", "c_tank", Position(400.0 + (i % 5) * 24.0, 80.0 + (i / 5) * 28.0), 270.0)
        }
        val canyonScene = ScenarioCatalog.baseScenario(
            id = "eng-p027-004-i1-canyon",
            map = canyonMap,
            definitions = mapOf("c_tank" to tank),
            units = spawns,
            worldSeed = 20270042L,
            players = players,
        )
        val cInit = assertIs<InitResult.Accepted>(SimulationContext.initialize(canyonScene))
        val cCtx = cInit.context
        try {
            for (i in 0 until 10) {
                cCtx.submit(MoveAction("mw-$i", "p1", "west-$i", Position(460.0, 120.0), cCtx.world))
                cCtx.submit(MoveAction("me-$i", "p2", "east-$i", Position(100.0, 120.0), cCtx.world))
            }
            for (s in 0 until 320) {
                val obs = cCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                for (u in obs.units) {
                    if (!u.alive) continue
                    val terrainShape = checkNotNull(UnitLocomotion.terrainHull(tank, MovementType.LAND, canyonMap.tileWidth, canyonMap.tileHeight))
                    assertTrue(
                        UnitContact.poseFits(terrainShape, u.position, u.heading, canyonGrid),
                        "I-1 canyon terrain penetration at step $s for ${u.unitId} at ${u.position}",
                    )
                }
            }
        } finally {
            cCtx.close()
        }
    }

    @Test
    fun invariant_i2_zero_hard_core_overlap_observable_stillness_attack_stop_and_strict_exterior_wall() {
        val defs = builtInDefs()
        val baseTank = defs.getValue("c_tank")
        // Unarmed soft tank for pure kinematic crossing & settling test (no deaths)
        val softTank = UnitDefinition(
            id = "soft_tank",
            className = baseTank.className,
            radius = 10.0,
            displayRadius = 10.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(hardCoreScale = 0.70, strictExteriorWall = false),
            retainedUnconsumed = baseTank.retainedUnconsumed,
            movementCollision = MovementCollisionShape.Circle(10.0),
            mass = 3000.0,
        )
        val strictCarrier = UnitDefinition(
            id = "strict_carrier",
            className = baseTank.className,
            radius = 18.0,
            displayRadius = 18.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(moveSpeed = 0.8, hardCoreScale = 0.65, strictExteriorWall = true),
            retainedUnconsumed = baseTank.retainedUnconsumed,
            movementCollision = MovementCollisionShape.Capsule(40.0, 24.0),
            mass = 12000.0,
        )
        val openMap = makeMap(40, 24, emptySet())
        val players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL))

        // 1. High-density 12v12 crossing: 0 rigid-core overlaps every single tick, then observable stillness
        val crossSpawns = mutableListOf<UnitSpawn>()
        for (i in 0 until 12) {
            crossSpawns += UnitSpawn("a-$i", "p1", "soft_tank", Position(140.0 + (i % 4) * 26.0, 180.0 + (i / 4) * 26.0), 90.0)
            crossSpawns += UnitSpawn("b-$i", "p2", "soft_tank", Position(520.0 + (i % 4) * 26.0, 180.0 + (i / 4) * 26.0), 270.0)
        }
        val crossScene = ScenarioCatalog.baseScenario(
            id = "eng-p027-004-i2-cross",
            map = openMap,
            definitions = mapOf("soft_tank" to softTank),
            units = crossSpawns,
            worldSeed = 20270043L,
            players = players,
        )
        val crossInit = assertIs<InitResult.Accepted>(SimulationContext.initialize(crossScene))
        val crossCtx = crossInit.context
        try {
            val gA = checkNotNull(crossCtx.requestGroupMove("p1", (0 until 12).map { "a-$it" }, Position(540.0, 210.0)))
            val gB = checkNotNull(crossCtx.requestGroupMove("p2", (0 until 12).map { "b-$it" }, Position(160.0, 210.0)))
            for (i in 0 until 12) {
                crossCtx.submitGroupMove(MoveAction("ma-$i", "p1", "a-$i", Position(540.0, 210.0), crossCtx.world), gA)
                crossCtx.submitGroupMove(MoveAction("mb-$i", "p2", "b-$i", Position(160.0, 210.0), crossCtx.world), gB)
            }
            var prevPos: Map<String, Position> = emptyMap()
            var maxTailJitter = 0.0
            var worstTailInfo = ""
            for (s in 0 until 640) {
                val obs = crossCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                val alive = obs.units.filter { it.alive }
                for (i in alive.indices) {
                    for (j in i + 1 until alive.size) {
                        val u1 = alive[i]; val u2 = alive[j]
                        val coreOverlap = UnitContact.posesOverlap(
                            softTank.hardCoreCollision, u1.position, u1.heading,
                            softTank.hardCoreCollision, u2.position, u2.heading,
                        )
                        assertTrue(!coreOverlap, "I-2 rigid-core overlap at step $s between ${u1.unitId} and ${u2.unitId}")
                    }
                }
                if (s >= 610) {
                    for (u in alive) {
                        val p0 = prevPos[u.unitId]
                        if (p0 != null) {
                            val d = hypot(u.position.x - p0.x, u.position.y - p0.y)
                            if (d > maxTailJitter) {
                                maxTailJitter = d
                                worstTailInfo = "step=$s unit=${u.unitId} pos=${u.position} tgt=${u.moveTarget} spd=${u.speed}"
                            }
                        }
                    }
                }
                prevPos = alive.associate { it.unitId to it.position }
            }
            assertTrue(maxTailJitter <= 1e-4, "I-2 observable stillness failed: tail jitter=$maxTailJitter ($worstTailInfo)")
        } finally {
            crossCtx.close()
        }

        // 2. Asymmetric strictExteriorWall = true vs softTank: 100% exterior wall intrusion MUST stay 0.0 every tick
        val wallScene = ScenarioCatalog.baseScenario(
            id = "eng-p027-004-i2-strict-wall",
            map = openMap,
            definitions = mapOf("soft_tank" to softTank, "strict_carrier" to strictCarrier),
            units = listOf(
                UnitSpawn("rv", "p1", "strict_carrier", Position(360.0, 240.0), 0.0),
                UnitSpawn("ram-1", "p2", "soft_tank", Position(260.0, 240.0), 90.0),
                UnitSpawn("ram-2", "p2", "soft_tank", Position(460.0, 240.0), 270.0),
                UnitSpawn("ram-3", "p2", "soft_tank", Position(360.0, 140.0), 180.0),
            ),
            worldSeed = 20270044L,
            players = players,
        )
        val wallInit = assertIs<InitResult.Accepted>(SimulationContext.initialize(wallScene))
        val wallCtx = wallInit.context
        try {
            wallCtx.submit(MoveAction("r1", "p2", "ram-1", Position(420.0, 240.0), wallCtx.world))
            wallCtx.submit(MoveAction("r2", "p2", "ram-2", Position(300.0, 240.0), wallCtx.world))
            wallCtx.submit(MoveAction("r3", "p2", "ram-3", Position(360.0, 320.0), wallCtx.world))
            for (s in 0 until 180) {
                val obs = wallCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                val rv = obs.units.single { it.unitId == "rv" }
                for (ram in obs.units) {
                    if (ram.unitId == "rv") continue
                    val fullClr = UnitContact.poseClearance(
                        strictCarrier.movementCollision, rv.position, rv.heading,
                        softTank.movementCollision, ram.position, ram.heading,
                    )
                    assertTrue(
                        fullClr >= -1e-4,
                        "I-2 strictExteriorWall 100% intrusion at step $s with ${ram.unitId}: clearance=$fullClr",
                    )
                }
            }
        } finally {
            wallCtx.close()
        }

        // 3. Entering weapon range stops pushing immediately
        val armedTank = cloneDef(baseTank, id = "armed_tank", hardCoreScale = 0.70)
        val targetDummy = UnitDefinition(
            id = "dummy_target",
            className = baseTank.className,
            radius = 10.0,
            displayRadius = 10.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(moveSpeed = 0.0),
            retainedUnconsumed = emptySet(),
            durability = com.rustedwarfare.reforge.core.content.DurabilityProfile(5000.0, null),
            movementCollision = MovementCollisionShape.Circle(10.0),
        )
        val range = armedTank.effectiveMaxAttackRange
        val rangeScene = ScenarioCatalog.baseScenario(
            id = "eng-p027-004-i2-range-stop",
            map = openMap,
            definitions = mapOf("armed_tank" to armedTank, "dummy_target" to targetDummy),
            units = listOf(
                UnitSpawn("shooter", "p1", "armed_tank", Position(200.0, 240.0), 90.0),
                UnitSpawn("target", "p2", "dummy_target", Position(200.0 + range + 40.0, 240.0), 270.0),
            ),
            worldSeed = 20270045L,
            players = players,
        )
        val rangeInit = assertIs<InitResult.Accepted>(SimulationContext.initialize(rangeScene))
        val rangeCtx = rangeInit.context
        try {
            assertIs<ActionResult.Accepted>(rangeCtx.submit(AttackAction("atk", "p1", "shooter", "target", rangeCtx.world)))
            var firedStep = -1
            var posAtFire: Position? = null
            var maxPushAfterFire = 0.0
            for (s in 0 until 200) {
                val obs = rangeCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                val shooter = obs.units.single { it.unitId == "shooter" }
                if (firedStep < 0 && obs.projectiles.any { it.sourceUnitId == "shooter" }) {
                    firedStep = s
                    posAtFire = shooter.position
                } else if (firedStep >= 0 && posAtFire != null) {
                    val push = shooter.position.x - posAtFire.x
                    if (push > maxPushAfterFire) maxPushAfterFire = push
                }
            }
            assertTrue(firedStep >= 0, "Expected armed unit to enter range and fire")
            assertTrue(maxPushAfterFire <= 6.0, "Unit must stop pushing upon entering weapon range; drifted=$maxPushAfterFire")
        } finally {
            rangeCtx.close()
        }
    }

    @Test
    fun in_place_capsule_with_inscribed_circle_hard_core_rotates_freely_inside_soft_shell() {
        val defs = builtInDefs()
        val baseTank = defs.getValue("c_tank")
        val capTank = UnitDefinition(
            id = "cap_tank",
            className = baseTank.className,
            radius = 16.0,
            displayRadius = 16.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(canTurnInPlace = true, hardCoreScale = 0.75, strictExteriorWall = false),
            retainedUnconsumed = baseTank.retainedUnconsumed,
            movementCollision = MovementCollisionShape.Capsule(32.0, 16.0),
            mass = 3000.0,
        )
        val openMap = makeMap(30, 20, emptySet())
        // Place 2 flank neighbors inside the 100% capsule swing circle (dist=19 < 16+16) but outside 75% inscribed circle core (6+6=12)
        val scene = ScenarioCatalog.baseScenario(
            id = "eng-p027-004-rot-free",
            map = openMap,
            definitions = mapOf("cap_tank" to capTank),
            units = listOf(
                UnitSpawn("center", "p1", "cap_tank", Position(200.0, 200.0), 0.0),
                UnitSpawn("left", "p1", "cap_tank", Position(181.0, 200.0), 0.0),
                UnitSpawn("right", "p1", "cap_tank", Position(219.0, 200.0), 0.0),
            ),
            worldSeed = 20270046L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val init = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene))
        val ctx = init.context
        try {
            // Order center unit to turn 90 deg east & move out: heading MUST NOT lock despite soft-shell overlap!
            ctx.submit(MoveAction("turn-east", "p1", "center", Position(360.0, 200.0), ctx.world))
            var turned = false
            for (s in 0 until 80) {
                val obs = ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                val c = obs.units.single { it.unitId == "center" }
                if (abs(c.heading - 90.0) < 15.0) {
                    turned = true
                    break
                }
            }
            assertTrue(turned, "In-place capsule with inscribed-circle rigid core must never lock heading inside soft shell")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun in_place_capsule_with_hard_core_scale_1_keeps_full_capsule_in_soa_and_unit_definition() {
        val defs = builtInDefs()
        val baseTank = defs.getValue("c_tank")
        val fullCapsule = UnitDefinition(
            id = "cap_full",
            className = baseTank.className,
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(canTurnInPlace = true, hardCoreScale = 1.0, strictExteriorWall = false),
            retainedUnconsumed = baseTank.retainedUnconsumed,
            movementCollision = MovementCollisionShape.Capsule(40.0, 16.0),
            mass = 3000.0,
        )
        val circleCoreCapsule = UnitDefinition(
            id = "cap_shrunk",
            className = baseTank.className,
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement.copy(canTurnInPlace = true, hardCoreScale = 0.75, strictExteriorWall = false),
            retainedUnconsumed = baseTank.retainedUnconsumed,
            movementCollision = MovementCollisionShape.Capsule(40.0, 16.0),
            mass = 3000.0,
        )
        assertEquals(MovementCollisionShape.Capsule(40.0, 16.0), fullCapsule.hardCoreCollision)
        assertEquals(MovementCollisionShape.Circle(6.0), circleCoreCapsule.hardCoreCollision)

        val openMap = makeMap(24, 20, emptySet())
        val scene = ScenarioCatalog.baseScenario(
            id = "eng-p027-004-soa-hard-core-align",
            map = openMap,
            definitions = mapOf("cap_full" to fullCapsule, "cap_shrunk" to circleCoreCapsule),
            units = listOf(
                UnitSpawn("u_full", "p1", "cap_full", Position(140.0, 160.0), 90.0),
                UnitSpawn("u_shrunk", "p1", "cap_shrunk", Position(260.0, 160.0), 90.0),
            ),
            worldSeed = 20270047L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val idx = ctx.currentStepState.spatialIndex
            idx.ensureFrozenReady()
            val soa = idx.soaSnapshot()
            val fullSlot = idx.navSlotOf("u_full")
            val shrunkSlot = idx.navSlotOf("u_shrunk")
            assertTrue(fullSlot >= 0 && shrunkSlot >= 0)
            assertFalse(soa.isCircleHardCore(fullSlot), "hardCoreScale=1.0 in-place capsule must NOT collapse to circle core in SoA")
            assertEquals(12.0, soa.coreHalfSpine(fullSlot, pairStrict = false), 1e-6)
            assertEquals(8.0, soa.coreCapRadius(fullSlot, pairStrict = false), 1e-6)
            assertTrue(soa.isCircleHardCore(shrunkSlot), "hardCoreScale=0.75 in-place capsule must use inscribed-circle core in SoA")
            assertEquals(0.0, soa.coreHalfSpine(shrunkSlot, pairStrict = false), 1e-6)
            assertEquals(6.0, soa.coreCapRadius(shrunkSlot, pairStrict = false), 1e-6)
        } finally {
            ctx.close()
        }
    }
}
