package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class EngP019005ExperimentalCompositeTest {
    private fun validPngBytes(): ByteArray =
        Files.readAllBytes(PointDefenseTestContent.native().imagePath)

    private fun writeDummyPng(dir: Path, name: String) {
        Files.write(dir.resolve(name), validPngBytes())
    }

    private fun openLandMap(widthTiles: Int = 60, heightTiles: Int = 60): MapDefinition {
        val water = BooleanArray(widthTiles * heightTiles) { false }
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(widthTiles * heightTiles) { 1 },
            blocking = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
            waterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { !water[it] }),
            hoverBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
            overCliffBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
            overCliffWaterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
            resourcePoolsOverride = BooleanArray(widthTiles * heightTiles) { false },
            waterCellsOverride = water,
            nativeLiquidCellsOverride = water,
        )
    }

    private fun loadPackFromFiles(files: Map<String, String>): LoadedContentPack {
        val dir = Files.createTempDirectory("reforge-p019-005-")
        try {
            for (png in listOf("body.png", "dead.png", "turret.png", "leg.png", "foot.png", "rotor.png", "arm1.png", "arm2.png", "lighting_charge.png", "plasma.png")) {
                writeDummyPng(dir, png)
            }
            for ((name, content) in files) {
                Files.writeString(dir.resolve(name), content.trimIndent())
            }
            val unitEntries = files.keys
                .filter { (it.endsWith(".json") || it.endsWith(".ini")) && it != "pack.json" }
                .joinToString(",\n") { """{ "type": "unit", "file": "$it" }""" }
            Files.writeString(
                dir.resolve("pack.json"),
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "test:p019-005",
                  "name": "P019-005 Test Pack",
                  "units": [
                    $unitEntries
                  ]
                }
                """.trimIndent(),
            )
            val result = ContentLoader.loadContentPack(dir)
            return assertIs<ContentResult.Success<LoadedContentPack>>(result, "Failed to load pack: $result").value
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun openOrFail(scenario: Scenario): SimulationContext {
        val result = SimulationContext.initialize(scenario)
        return assertIs<InitResult.Accepted>(result, "SimulationContext.initialize failed: $result").context
    }

    @Test
    fun `composite mobile experimental carrier produces while moving, self-repairs, fires 6 turrets, defends projectiles and intercepts nukes`() {
        val siloRoot = ReadOnlyTestContentPacks.publicFixturesRoot().resolve("nuclear-silo/ini/package")
        val nukeSilo = ReadOnlyTestContentPacks.loadStaticPack(siloRoot).units.getValue("nukeLauncherC")
        val pack = loadPackFromFiles(
            mapOf(
                "miniTank.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "miniTank", "maxHp": 200, "mass": 500, "radius": 10, "price": 300, "buildSpeed": 0.02 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 1.4, "moveAccelerationSpeed": 0.1, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 3.0, "turnAcceleration": 0.2 }
                }
                """,
                "targetDummy.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "targetDummy", "maxHp": 1200, "mass": 2000, "radius": 20, "price": 500, "buildSpeed": 0.002 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 0.5, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.05, "maxTurnSpeed": 1.0, "turnAcceleration": 0.1 },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "canAttackFlyingUnits": true, "maxAttackRange": 420, "shootDelay": 5, "turretSize": 8, "turretTurnSpeed": 99 },
                  "weapons": [{ "name": "rapidGun", "x": 0, "y": 4, "projectile": "shell" }],
                  "projectiles": [{ "name": "shell", "directDamage": 45, "life": 120, "speed": 4.0 }]
                }
                """,
                "compositeCarrier.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "compositeCarrier",
                    "maxHp": 8000,
                    "selfRegenRate": 2.5,
                    "mass": 9000,
                    "radius": 28,
                    "price": 12000,
                    "buildSpeed": 0.0004,
                    "generation_credits": 5,
                    "generation_delay": 40,
                    "isBuilder": true,
                    "autoRepair": true,
                    "nanoRange": 120,
                    "nanoRepairSpeed": 1.5,
                    "productionUnits": "miniTank",
                    "nanoFactorySpeed": 2.0
                  },
                  "graphics": {
                    "image": "body.png",
                    "image_wreak": "dead.png",
                    "total_frames": 1,
                    "image_arm1": "arm1.png",
                    "image_arm2": "arm2.png"
                  },
                  "movement": {
                    "movementType": "HOVER",
                    "moveSpeed": 0.9,
                    "moveAccelerationSpeed": 0.04,
                    "moveDecelerationSpeed": 0.06,
                    "maxTurnSpeed": 1.5,
                    "turnAcceleration": 0.08,
                    "targetHeight": 18,
                    "canTurnInPlace": true,
                    "reverseSpeedPercentage": 0.6
                  },
                  "attack": {
                    "canAttack": true,
                    "canAttackLandUnits": true,
                    "canAttackFlyingUnits": true,
                    "maxAttackRange": 360,
                    "shootDelay": 20,
                    "turretSize": 8,
                    "turretTurnSpeed": 99
                  },
                  "weapons": [
                    { "name": "cannon1", "x": -10, "y": 10, "projectile": "bolt", "chargeEffectImage": "lighting_charge.png", "warmup": 4 },
                    { "name": "cannon2", "x": 10, "y": 10, "projectile": "bolt" },
                    { "name": "cannon3", "x": -10, "y": -8, "projectile": "bolt" },
                    { "name": "cannon4", "x": 10, "y": -8, "projectile": "bolt" },
                    { "name": "cannon5", "x": 0, "y": 14, "projectile": "bolt" },
                    { "name": "pd", "x": 0, "y": 4, "projectile": "pdBeam", "laserDefenceEnergyUse": 0.45, "limitingRange": 160 },
                    {
                      "name": "antiNuke", "x": 0, "y": 0, "projectile": "antiNukeProj",
                      "interceptProjectiles_withTags": "nuke",
                      "interceptProjectiles_andUnderDistance": 1100,
                      "interceptProjectiles_andTargetingGroundUnderDistance": 600,
                      "interceptProjectiles_andOverHeight": 20
                    }
                  ],
                  "projectiles": [
                    { "name": "bolt", "directDamage": 20, "life": 90, "speed": 5.5, "image": "plasma.png" },
                    { "name": "pdBeam", "directDamage": 0, "life": 15, "speed": 8.0 },
                    {
                      "name": "antiNukeProj",
                      "directDamage": 500,
                      "life": 120,
                      "speed": 1.0,
                      "deflectionPower": -1,
                      "targetSpeed": 9.0,
                      "targetSpeedAcceleration": 0.3,
                      "ballistic": true,
                      "ballistic_delaymove_height": 30,
                      "ballistic_height": 110
                    }
                  ],
                  "actions": [
                    {
                      "name": "buildAntiNuke",
                      "text": "Build Anti-Nuke",
                      "price": 4000,
                      "buildSpeed": 0.05,
                      "addResources": "ammo=1"
                    }
                  ]
                }
                """,
            ),
        )
        val compositeDef = pack.units.getValue("compositeCarrier")
        assertNotNull(compositeDef.pointDefense)
        assertNotNull(compositeDef.production)
        assertEquals(FactoryExitProfile.AUTHORED_MOBILE, compositeDef.production!!.exitProfile)
        assertNotNull(compositeDef.maintenance)
        assertNotNull(compositeDef.arm1ImagePath)
        assertNotNull(compositeDef.arm2ImagePath)
        val firstWeapon = compositeDef.combat!!.namedWeapons!!.ordered.first { it.name == "cannon1" }
        assertNotNull(firstWeapon.chargeEffectImagePath)
        assertEquals("plasma.png", firstWeapon.projectile.appearance?.imagePath?.fileName?.toString())

        val defs = pack.units + mapOf("nukeLauncherC" to nukeSilo)
        val scene = Scenario(
            "composite-carrier-test",
            openLandMap(70, 70),
            defs,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            listOf(
                UnitSpawn("carrier", "p1", "compositeCarrier", Position(300.0, 600.0), 90.0),
                UnitSpawn("enemy", "p2", "targetDummy", Position(520.0, 600.0), 270.0),
                UnitSpawn("silo", "p2", "nukeLauncherC", Position(1150.0, 600.0), 0.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(202, -1, mapOf("carrier" to 1L, "enemy" to 2L, "silo" to 3L), 10L),
            EconomyContract(mapOf("p1" to 25000L, "p2" to 25000L)),
        )
        val ctx = openOrFail(scene)
        try {
            val carrierStartX = ctx.observe().units.single { it.unitId == "carrier" }.position.x
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("mv", "p1", "carrier", Position(420.0, 600.0), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("prod", "p1", "carrier", "miniTank", "a".repeat(32), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("an", "p1", "carrier", "buildAntiNuke", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("nk", "p2", "silo", "buildNuke", ctx.world)))

            var sawProducedMiniTank = false
            var sawPdIntercept = false
            var sawCarrierMoved = false
            var lowestHp = 8000.0
            val firedTurrets = mutableSetOf<String>()
            for (tick in 0L until 420L) {
                val frame = ctx.advance(Step(tick, 1.0, "sim-tick"))
                for (pev in frame.projectileEvents) {
                    if (pev.kind == "deflected") sawPdIntercept = true
                }
                for (p in frame.projectiles) {
                    if (p.sourceUnitId == "carrier" && p.sourceWeaponName != null) {
                        firedTurrets += p.sourceWeaponName!!
                    }
                }
                if (frame.units.any { it.typeId == "miniTank" && it.alive }) sawProducedMiniTank = true
                val curCarrier = frame.units.single { it.unitId == "carrier" }
                if (curCarrier.position.x > carrierStartX + 10.0) sawCarrierMoved = true
                if (curCarrier.health!! < lowestHp) lowestHp = curCarrier.health!!
            }
            assertTrue(sawCarrierMoved, "Composite carrier must keep moving while fighting & producing")
            assertTrue(sawProducedMiniTank, "Mobile carrier production must spawn miniTank directly around moving carrier")
            assertTrue(sawPdIntercept, "Built-in laser PD turret must intercept enemy rapidGun projectiles")
            assertTrue(firedTurrets.containsAll(listOf("cannon1", "cannon2", "cannon3", "cannon4", "cannon5")),
                "All 5 attack cannons must fire; saw $firedTurrets")

            val carrierObs = ctx.observe().units.single { it.unitId == "carrier" }
            assertEquals(1, carrierObs.unitActions!!.stockpile, "Anti-nuke ammo must finish building on composite carrier")
            assertTrue(lowestHp < 8000.0 && carrierObs.health!! > lowestHp,
                "Composite carrier must self-regen/repair after taking damage (lowestHp=$lowestHp now=${carrierObs.health})")

            // Finish building enemy nuke, launch it at carrier, and verify built-in antiNuke turret intercepts it in flight
            var step = 420L
            repeat(3000) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("launch-nuke", "p2", "silo", "launchNuke", ctx.world, target = carrierObs.position)),
            )
            var sawAntiNukeLaunch = false
            var interceptedNuke = false
            for (t in 0 until 900) {
                val frame = ctx.advance(Step(step++, 1.0, "sim-tick"))
                if (frame.projectiles.any { it.sourceUnitId == "carrier" && it.sourceWeaponName == "antiNuke" }) {
                    sawAntiNukeLaunch = true
                }
                if (sawAntiNukeLaunch && frame.units.single { it.unitId == "carrier" }.unitActions!!.stockpile == 0 &&
                    frame.projectiles.none { it.sourceUnitId == "silo" }
                ) {
                    interceptedNuke = true
                    break
                }
            }
            assertTrue(sawAntiNukeLaunch, "Composite carrier antiNuke turret must fire interceptor projectile")
            assertTrue(interceptedNuke, "Composite carrier antiNuke turret must expend ammo and intercept enemy nuke")
            assertTrue(ctx.observe().units.single { it.unitId == "carrier" }.health!! > 5000.0,
                "Carrier must remain unharmed by intercepted nuke")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `dual-state gunship takeoff and landing preserves hp ratio, ammo, switches shield and PD, and refunds dropped paid queue`() {
        val pack = loadPackFromFiles(
            mapOf(
                "miniUnit.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "miniUnit", "maxHp": 150, "mass": 400, "radius": 9, "price": 200, "buildSpeed": 0.02 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 1.2, "moveAccelerationSpeed": 0.1, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 3.0, "turnAcceleration": 0.2 }
                }
                """,
                "sniperDummy.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "sniperDummy", "maxHp": 5000, "mass": 2000, "radius": 20, "price": 500, "buildSpeed": 0.002 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE", "moveSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "maxTurnSpeed": 0, "turnAcceleration": 0 },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "canAttackFlyingUnits": true, "maxAttackRange": 500, "shootDelay": 50, "turretSize": 8, "turretTurnSpeed": 99 },
                  "weapons": [{ "name": "shot", "x": 0, "y": 4, "projectile": "heavyShot" }],
                  "projectiles": [{ "name": "heavyShot", "directDamage": 3000, "life": 80, "speed": 10.0 }]
                }
                """,
                "gunshipFlying.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "gunshipFlying",
                    "maxHp": 6000,
                    "mass": 6000,
                    "radius": 25,
                    "price": 10000,
                    "buildSpeed": 0.0005,
                    "productionUnits": "miniUnit"
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": {
                    "movementType": "HOVER",
                    "moveSpeed": 1.5,
                    "moveAccelerationSpeed": 0.05,
                    "moveDecelerationSpeed": 0.08,
                    "maxTurnSpeed": 2.0,
                    "turnAcceleration": 0.1,
                    "targetHeight": 32
                  },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 250, "shootDelay": 30, "turretSize": 8, "turretTurnSpeed": 99 },
                  "weapons": [
                    { "name": "main", "x": 0, "y": 5, "projectile": "shot" },
                    { "name": "antiNuke", "x": 0, "y": 0, "projectile": "an", "interceptProjectiles_withTags": "nuke", "interceptProjectiles_andUnderDistance": 900, "interceptProjectiles_andTargetingGroundUnderDistance": 500 }
                  ],
                  "projectiles": [
                    { "name": "shot", "directDamage": 20, "life": 60, "speed": 5.0 },
                    {
                      "name": "an",
                      "directDamage": 500,
                      "life": 80,
                      "speed": 1.0,
                      "deflectionPower": -1,
                      "targetSpeed": 9.0,
                      "targetSpeedAcceleration": 0.3,
                      "ballistic": true,
                      "ballistic_delaymove_height": 30,
                      "ballistic_height": 110
                    }
                  ],
                  "actions": [
                    {
                      "name": "land",
                      "text": "Land",
                      "convertTo": "gunshipLanded",
                      "buildSpeed": 0.25
                    }
                  ]
                }
                """,
                "gunshipLanded.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "gunshipLanded",
                    "maxHp": 9000,
                    "mass": 9000,
                    "radius": 25,
                    "price": 10000,
                    "buildSpeed": 0.0005,
                    "productionUnits": "miniUnit"
                  },
                  "abilities": [
                    { "name": "shield", "type": "shield", "maximum": 5000, "regeneration": 0.2 }
                  ],
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": {
                    "movementType": "NONE",
                    "moveSpeed": 0,
                    "moveAccelerationSpeed": 0,
                    "moveDecelerationSpeed": 0,
                    "maxTurnSpeed": 0,
                    "turnAcceleration": 0
                  },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 250, "shootDelay": 30, "turretSize": 8, "turretTurnSpeed": 99 },
                  "weapons": [
                    { "name": "main", "x": 0, "y": 5, "projectile": "shot" },
                    { "name": "pd", "x": 0, "y": 3, "projectile": "pd", "laserDefenceEnergyUse": 0.05, "limitingRange": 160 }
                  ],
                  "projectiles": [
                    { "name": "shot", "directDamage": 20, "life": 60, "speed": 5.0 },
                    { "name": "pd", "directDamage": 0, "life": 15, "speed": 8.0 }
                  ],
                  "actions": [
                    {
                      "name": "takeoff",
                      "text": "Takeoff",
                      "convertTo": "gunshipFlying",
                      "buildSpeed": 0.25,
                      "highPriorityQueue": true
                    },
                    {
                      "name": "buildAntiNuke",
                      "text": "Build AntiNuke",
                      "price": 4000,
                      "buildSpeed": 0.05,
                      "addResources": "ammo=1"
                    }
                  ]
                }
                """,
            ),
        )
        val scene = Scenario(
            "gunship-dual-state-test",
            openLandMap(50, 50),
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            listOf(
                UnitSpawn("ship", "p1", "gunshipFlying", Position(400.0, 400.0), 90.0),
                UnitSpawn("sniper", "p2", "sniperDummy", Position(450.0, 400.0), 270.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(202, -1, mapOf("ship" to 1L, "sniper" to 2L), 10L),
            EconomyContract(mapOf("p1" to 20000L, "p2" to 0L)),
        )
        val ctx = openOrFail(scene)
        try {
            // Let sniper fire once to reduce ship HP below 6000
            for (t in 0L until 12L) ctx.advance(Step(t, 1.0, "sim-tick"))
            val shipDamaged = ctx.observe().units.single { it.unitId == "ship" }
            assertEquals(3000.0, shipDamaged.health!!, 1e-3)

            // Move sniper away? Even better, land cleanly; next shot would hit 5000 shield once landed!
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("land", "p1", "ship", "land", ctx.world)))
            for (t in 12L until 22L) ctx.advance(Step(t, 1.0, "sim-tick"))
            val landed = ctx.observe().units.single { it.unitId == "ship" }
            assertEquals("gunshipLanded", landed.typeId)
            assertEquals(4500.0, landed.health!!, 1e-3, "Health ratio 50% must preserve across landing conversion")
            assertEquals(5000f, landed.shield!!.maximum, 1e-3f)
            assertEquals(5000f, landed.shield!!.current, 1e-3f)

            // Build 1 antiNuke, then queue a 2nd paid antiNuke + mobile unit and immediately takeoff!
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("an1", "p1", "ship", "buildAntiNuke", ctx.world)))
            for (t in 22L until 52L) ctx.advance(Step(t, 1.0, "sim-tick"))
            val creditsBeforeSecondAn = ctx.observe().economy!!.balances.getValue("p1")
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("an2", "p1", "ship", "buildAntiNuke", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("mu", "p1", "ship", "miniUnit", "b".repeat(32), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("takeoff", "p1", "ship", "takeoff", ctx.world)))
            for (t in 52L until 65L) ctx.advance(Step(t, 1.0, "sim-tick"))

            val flyingAgain = ctx.observe().units.single { it.unitId == "ship" }
            assertEquals("gunshipFlying", flyingAgain.typeId)
            assertNull(flyingAgain.shield, "Flying state has no shield")
            assertEquals(1, flyingAgain.unitActions!!.stockpile, "Built anti-nuke ammo must remain visible on flying form via interception turret")
            val creditsNow = ctx.observe().economy!!.balances.getValue("p1")
            assertTrue(creditsNow >= creditsBeforeSecondAn - 200L,
                "Dropped paid buildAntiNuke must refund 4000 credits on takeoff (before=$creditsBeforeSecondAn now=$creditsNow)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `JSON dynamic legs array parses SIX_LEGGED spider with moveWarmUp and directional shield parses cleanly`() {
        val pack = loadPackFromFiles(
            mapOf(
                "spiderShield.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "spiderShield",
                    "maxHp": 7000,
                    "mass": 8000,
                    "radius": 26,
                    "price": 9000,
                    "buildSpeed": 0.0005
                  },
                  "abilities": [
                    { "name": "shield", "type": "shield", "maximum": 3500, "directional": true }
                  ],
                  "graphics": { "image": "body.png", "image_wreak": "dead.png", "total_frames": 1 },
                  "movement": {
                    "movementType": "OVER_CLIFF",
                    "moveSpeed": 0.85,
                    "moveAccelerationSpeed": 0.04,
                    "moveDecelerationSpeed": 0.06,
                    "maxTurnSpeed": 1.6,
                    "turnAcceleration": 0.08
                  },
                  "legs": [
                    { "name": "1", "x": -18, "y": 14, "image_leg": "leg.png", "image_foot": "foot.png", "moveWarmUp": "0.1s" },
                    { "name": "2", "x": 18, "y": 14 },
                    { "name": "3", "x": -22, "y": 0 },
                    { "name": "4", "x": 22, "y": 0 },
                    { "name": "5", "x": -18, "y": -14 },
                    { "name": "6", "x": 18, "y": -14 }
                  ]
                }
                """,
            ),
        )
        val spider = pack.units.getValue("spiderShield")
        assertNotNull(spider.mech)
        assertEquals(MechKind.SIX_LEGGED, spider.mech!!.kind)
        assertEquals(6, spider.mech!!.legs.size)
        assertEquals(6.0, spider.mech!!.legs.first().warmUp, 1e-6)
        assertTrue(spider.shield!!.directional)
    }

    @Test
    fun `heterogeneous conversion safely initializes energy from zero, preserves distinct weapon instances without aliasing, and rejects production mismatch`() {
        val pack = loadPackFromFiles(
            mapOf(
                "formA.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "formA", "maxHp": 1000, "mass": 2000, "radius": 16, "price": 1000, "buildSpeed": 0.002 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "HOVER", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.1, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 2.0, "turnAcceleration": 0.1 },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 240, "shootDelay": 20, "turretSize": 8, "turretTurnSpeed": 99 },
                  "weapons": [
                    { "name": "alpha", "x": 0, "y": 4, "projectile": "p" },
                    { "name": "beta", "x": 0, "y": -4, "projectile": "p" }
                  ],
                  "projectiles": [{ "name": "p", "directDamage": 10, "life": 60, "speed": 6.0 }],
                  "actions": [{ "name": "toB", "text": "To B", "convertTo": "formB", "buildSpeed": 0.5 }]
                }
                """,
                "formB.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "formB", "maxHp": 2000, "mass": 2000, "radius": 16, "price": 1000, "buildSpeed": 0.002, "energyMax": 5.0, "energyRegen": 0.01 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE", "moveSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "maxTurnSpeed": 0, "turnAcceleration": 0 },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 240, "shootDelay": 20, "turretSize": 8, "turretTurnSpeed": 99 },
                  "weapons": [
                    { "name": "gamma", "x": 0, "y": 6, "projectile": "p" },
                    { "name": "alpha", "x": 0, "y": 4, "projectile": "p" }
                  ],
                  "projectiles": [{ "name": "p", "directDamage": 10, "life": 60, "speed": 6.0 }],
                  "actions": [{ "name": "toA", "text": "To A", "convertTo": "formA", "buildSpeed": 0.5 }]
                }
                """,
                "dummy.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "dummy", "maxHp": 5000, "mass": 2000, "radius": 16, "price": 500, "buildSpeed": 0.002 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE", "moveSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "maxTurnSpeed": 0, "turnAcceleration": 0 }
                }
                """,
            ),
        )
        val scene = Scenario(
            "hetero-conv-test",
            openLandMap(40, 40),
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            listOf(
                UnitSpawn("u1", "p1", "formA", Position(200.0, 200.0), 0.0),
                UnitSpawn("e1", "p2", "dummy", Position(260.0, 200.0), 180.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(202, -1, mapOf("u1" to 1L, "e1" to 2L), 10L),
            EconomyContract(mapOf("p1" to 1000L, "p2" to 0L)),
        )
        val ctx = openOrFail(scene)
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("c1", "p1", "u1", "toB", ctx.world)))
            for (t in 1L..5L) ctx.advance(Step(t, 1.0, "sim-tick"))
            val obsB = ctx.observePlayer(ctx.world, "p1")
            val uB = obsB.units.single { it.unitId == "u1" }
            assertEquals("formB", uB.typeId)
            assertEquals(5f, uB.energy!!.current, 1e-3f)
            val weaponsB = obsB.weapons.filter { it.unitId == "u1" }.associateBy { it.weaponName }
            assertEquals(setOf("gamma", "alpha"), weaponsB.keys)
            // alpha was previously warmed/cooling down while newly added gamma starts fresh with cooldown 0
            assertNotEquals(weaponsB.getValue("gamma").cooldown, weaponsB.getValue("alpha").cooldown)
        } finally {
            ctx.close()
        }

        // Verify production mismatch across custom-unit conversion is rejected at initialization
        val prodMismatch = loadPackFromFiles(
            mapOf(
                "mini.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "mini", "maxHp": 100, "mass": 200, "radius": 8, "price": 100, "buildSpeed": 0.01 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.1, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 2.0, "turnAcceleration": 0.1 }
                }
                """,
                "prodForm.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "prodForm", "maxHp": 1000, "mass": 2000, "radius": 16, "price": 1000, "buildSpeed": 0.002, "productionUnits": "mini" },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "HOVER", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.1, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 2.0, "turnAcceleration": 0.1 },
                  "actions": [{ "name": "dropProd", "text": "Drop", "convertTo": "noProdForm", "buildSpeed": 0.5 }]
                }
                """,
                "noProdForm.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "noProdForm", "maxHp": 1000, "mass": 2000, "radius": 16, "price": 1000, "buildSpeed": 0.002 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE", "moveSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "maxTurnSpeed": 0, "turnAcceleration": 0 },
                  "actions": [{ "name": "restoreProd", "text": "Restore", "convertTo": "prodForm", "buildSpeed": 0.5 }]
                }
                """,
            ),
        )
        val rejectedInit = SimulationContext.initialize(
            Scenario(
                "prod-mismatch-reject",
                openLandMap(30, 30),
                prodMismatch.units,
                listOf(Player("p1", PlayerControl.LOCAL, "A")),
                listOf(UnitSpawn("u1", "p1", "prodForm", Position(200.0, 200.0), 0.0)),
                CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                MovementContract(16.0, 4.0),
                null,
                null,
                EconomyContract(mapOf("p1" to 1000L)),
            ),
        )
        assertIs<InitResult.Rejected>(rejectedInit)
    }
}
