package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

class EngP019004MechanismsTest {
    private fun validPngBytes(): ByteArray =
        Files.readAllBytes(PointDefenseTestContent.native().imagePath)

    private fun writeDummyPng(dir: Path, name: String) {
        Files.write(dir.resolve(name), validPngBytes())
    }

    private fun mixedWaterLandMap(widthTiles: Int = 50, heightTiles: Int = 50): MapDefinition {
        val water = BooleanArray(widthTiles * heightTiles) { idx -> (idx % widthTiles) < widthTiles / 2 }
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
            resourcePoolsOverride = BooleanArray(widthTiles * heightTiles) { idx ->
                (idx % widthTiles == 35) && (idx / widthTiles == 25)
            },
            waterCellsOverride = water,
            nativeLiquidCellsOverride = water,
        )
    }

    private fun openOrFail(scenario: Scenario): SimulationContext {
        val result = SimulationContext.initialize(scenario)
        return assertIs<InitResult.Accepted>(result, "SimulationContext.initialize failed: $result").context
    }

    private fun loadPackFromFiles(files: Map<String, String>): LoadedContentPack {
        val dir = Files.createTempDirectory("reforge-p019-004-")
        try {
            writeDummyPng(dir, "body.png")
            writeDummyPng(dir, "dead.png")
            writeDummyPng(dir, "turret.png")
            writeDummyPng(dir, "back.png")
            for ((name, content) in files) {
                Files.writeString(dir.resolve(name), content.trimIndent())
            }
            val unitEntries = files.keys
                .filter { it.endsWith(".json") && it != "pack.json" }
                .joinToString(",\n") { """{ "type": "unit", "file": "$it" }""" }
            Files.writeString(
                dir.resolve("pack.json"),
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "test:p019-004",
                  "name": "P019-004 Test Pack",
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

    @Test
    fun `parameterized custom submarines support diving, buoyant surfacing push, underwater stealth, and anti-sub torpedoes`() {
        val pack = loadPackFromFiles(
            mapOf(
                "heavySub.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "heavySub", "maxHp": 1000, "mass": 4000, "radius": 18, "price": 5500, "buildSpeed": 0.0004 },
                  "graphics": { "image": "body.png", "image_wreak": "dead.png", "total_frames": 1 },
                  "movement": {
                    "movementType": "WATER", "moveSpeed": 0.7, "moveAccelerationSpeed": 0.02, "moveDecelerationSpeed": 0.05,
                    "maxTurnSpeed": 1.2, "turnAcceleration": 0.06, "targetHeight": -8, "canDive": true,
                    "surfaceHeight": 1.0, "submergedSpeed": 0.7
                  },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "canAttackFlyingUnits": false, "canAttackUnderwaterUnits": true, "maxAttackRange": 210, "shootDelay": 40, "turretSize": 10, "turretTurnSpeed": 5 },
                  "weapons": [{ "name": "torpedo", "x": 0, "y": 4, "projectile": "torp" }],
                  "projectiles": [{ "name": "torp", "directDamage": 95, "life": 120, "speed": 4.0 }]
                }
                """,
                "surfaceCannon.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "surfaceDestroyer", "maxHp": 900, "mass": 3000, "radius": 16, "price": 1200, "buildSpeed": 0.001 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "WATER", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.04, "moveDecelerationSpeed": 0.08, "maxTurnSpeed": 2.0, "turnAcceleration": 0.1 },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "canAttackFlyingUnits": false, "canAttackUnderwaterUnits": false, "maxAttackRange": 250, "shootDelay": 20, "turretSize": 8, "turretTurnSpeed": 6 },
                  "weapons": [{ "name": "gun", "x": 0, "y": 4, "projectile": "shell" }],
                  "projectiles": [{ "name": "shell", "directDamage": 50, "life": 60, "speed": 6.0 }]
                }
                """,
                "antiSubCorvette.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "antiSubCorvette", "maxHp": 700, "mass": 2000, "radius": 15, "price": 900, "buildSpeed": 0.001 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "WATER", "moveSpeed": 1.1, "moveAccelerationSpeed": 0.04, "moveDecelerationSpeed": 0.08, "maxTurnSpeed": 2.5, "turnAcceleration": 0.1 },
                  "attack": { "canAttack": true, "canAttackLandUnits": false, "canAttackFlyingUnits": false, "canAttackUnderwaterUnits": true, "maxAttackRange": 240, "shootDelay": 25, "turretSize": 8, "turretTurnSpeed": 99 },
                  "weapons": [{ "name": "depthCharge", "x": 0, "y": 4, "projectile": "dc" }],
                  "projectiles": [{ "name": "dc", "directDamage": 45, "life": 100, "speed": 4.0 }]
                }
                """,
            ),
        )
        val heavySub = pack.units.getValue("heavySub")
        val subProfile = assertNotNull(heavySub.movement.submersible)
        assertEquals(-8.0, subProfile.submergedHeight)

        val scene = Scenario(
            "custom-sub-combat",
            mixedWaterLandMap(50, 50),
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            listOf(
                UnitSpawn("hsub", "p1", "heavySub", Position(200.0, 400.0), 90.0, initialSubmarineSurfaced = false),
                UnitSpawn("blocker", "p2", "surfaceDestroyer", Position(202.0, 400.0), 270.0),
                UnitSpawn("asw", "p2", "antiSubCorvette", Position(320.0, 400.0), 270.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(202, -1, mapOf("hsub" to 1L, "blocker" to 2L, "asw" to 3L), 10L),
            EconomyContract(mapOf("p1" to 0L, "p2" to 0L)),
        )
        val ctx = openOrFail(scene)
        try {
            var submergedHitByAntiSub = false
            var surfaceFiredAtSub = false
            for (tick in 0L until 45L) {
                val frame = ctx.advance(Step(tick, 1.0, "sim-tick"))
                if (frame.events.any { it.kind == "projectile-fired" && it.unitId == "blocker" }) surfaceFiredAtSub = true
                if (frame.projectileEvents.any { it.kind == "impact" && it.projectile.sourceUnitId == "asw" }) submergedHitByAntiSub = true
            }
            assertFalse(surfaceFiredAtSub, "Non-antisub surface destroyer must not engage submerged custom heavySub")
            assertTrue(submergedHitByAntiSub, "Anti-sub corvette must detect and hit submerged custom heavySub")
            val subBeforeSurface = ctx.observe().units.single { it.unitId == "hsub" }
            assertTrue(subBeforeSurface.submarine!!.underwater)

            // Surface directly underneath overlapping surface vessel -> BuoyantDepenetration must part cleanly with zero overlap
            assertIs<ActionResult.Accepted>(ctx.submit(SubmarineDepthAction("surf", "p1", "hsub", true, ctx.world)))
            for (tick in 45L until 200L) {
                val frame = ctx.advance(Step(tick, 1.0, "sim-tick"))
                val hsubObs = frame.units.single { it.unitId == "hsub" }
                if (!hsubObs.submarine!!.underwater) {
                    val blkObs = frame.units.single { it.unitId == "blocker" }
                    assertFalse(
                        UnitContact.posesOverlap(
                            heavySub.movementCollision, hsubObs.position, hsubObs.heading,
                            pack.units.getValue("surfaceDestroyer").movementCollision, blkObs.position, blkObs.heading,
                        ),
                        "BuoyantDepenetration must prevent overlap when custom heavySub surfaces under surface ship",
                    )
                    break
                }
            }
            assertFalse(ctx.observe().units.single { it.unitId == "hsub" }.submarine!!.underwater)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `weaponless high-sight spyDrone and unarmed outpostT1 to outpostT2 upgrade work under automatic fog`() {
        val pack = loadPackFromFiles(
            mapOf(
                "spyDrone.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "spyDrone", "maxHp": 1500, "mass": 500, "radius": 14, "price": 1500, "buildSpeed": "8s",
                    "fogOfWarSightRange": 22, "selfRegenRate": 0.1
                  },
                  "graphics": { "image": "body.png", "image_wreak": "dead.png", "total_frames": 1 },
                  "movement": {
                    "movementType": "AIR", "moveSpeed": 1.6, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.05,
                    "maxTurnSpeed": 3.0, "turnAcceleration": 0.2, "targetHeight": 30, "startingHeightOffset": 30,
                    "moveSlidingMode": true, "moveIgnoringBody": true, "reverseSpeedPercentage": 0.1
                  }
                }
                """,
                "outpostT1.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "outpostT1", "maxHp": 1500, "radius": 20, "price": 1500, "buildSpeed": 0.0005,
                    "isBuilding": true, "footprint": "-1,-1,1,1", "constructionFootprint": "-1,-1,1,1",
                    "fogOfWarSightRange": 34, "showRangeUIGuide": true
                  },
                  "graphics": { "image": "body.png", "image_wreak": "dead.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "actions": [
                    { "name": "upgradeT2", "convertTo": "outpostT2", "price": 2000, "buildSpeed": 0.05 }
                  ]
                }
                """,
                "outpostT2.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "outpostT2", "maxHp": 1500, "radius": 20, "price": 3500, "buildSpeed": 0.0003,
                    "isBuilding": true, "footprint": "-1,-1,1,1", "constructionFootprint": "-1,-1,1,1",
                    "fogOfWarSightRange": 44, "showRangeUIGuide": true, "techLevel": 2
                  },
                  "graphics": { "image": "body.png", "image_wreak": "dead.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" }
                }
                """,
            ),
        )
        val spy = pack.units.getValue("spyDrone")
        val op1 = pack.units.getValue("outpostT1")
        val op2 = pack.units.getValue("outpostT2")
        assertNull(spy.combat)
        assertNull(op1.combat)
        assertTrue(op1.showRangeUIGuide)
        assertEquals(22, spy.fogOfWarSightRange)
        assertEquals(34, op1.fogOfWarSightRange)
        assertEquals(44, op2.fogOfWarSightRange)

        val scene = Scenario(
            "weaponless-recon-outpost",
            mixedWaterLandMap(140, 60),
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            listOf(
                UnitSpawn("outpost", "p1", "outpostT1", Position(1800.0, 600.0), 0.0),
                UnitSpawn("drone", "p1", "spyDrone", Position(1300.0, 600.0), 90.0),
                UnitSpawn("distantEnemy", "p2", "spyDrone", Position(1800.0 + 38 * 20.0, 600.0), 270.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            CombatContract(303, -1, mapOf("outpost" to 1L, "drone" to 2L, "distantEnemy" to 3L), 10L),
            EconomyContract(mapOf("p1" to 3000L, "p2" to 0L)),
        )
        val ctx = openOrFail(scene)
        try {
            ctx.advance(Step(0, 1.0, "sim-tick"))
            assertFalse(ctx.matchRules.isVisibleTo("p1", Position(1800.0 + 38 * 20.0, 600.0)),
                "At outpostT1 (sight=34), enemy 38 tiles away must still be outside vision")
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("up-op2", "p1", "outpost", "upgradeT2", ctx.world)))
            for (tick in 1L..30L) {
                ctx.advance(Step(tick, 1.0, "sim-tick"))
            }
            assertEquals("outpostT2", ctx.observe().units.single { it.unitId == "outpost" }.typeId)
            assertTrue(ctx.matchRules.isVisibleTo("p1", Position(1800.0 + 38 * 20.0, 600.0)),
                "Upgrading to outpostT2 (sight=44) must immediately expand vision ring to reveal 38 tiles away")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `linkDelayWithTurret exclusive-domain mounts share cooldown cleanly without double-volley and flak splashes air clusters`() {
        val pack = loadPackFromFiles(
            mapOf(
                "heavyTank.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "heavyTank", "maxHp": 600, "mass": 3000, "radius": 18, "price": 800, "buildSpeed": 0.0011 },
                  "graphics": { "image": "body.png", "image_turret": "turret.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 0.7, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 2.0, "turnAcceleration": 0.2 },
                  "attack": { "canAttack": true, "turretMultiTargeting": true, "maxAttackRange": 200, "shootDelay": 70, "turretSize": 10, "turretTurnSpeed": 15 },
                  "weapons": [
                    { "name": "cannon", "x": 0, "y": 4, "projectile": "shell", "delay": 70, "canAttackLandUnits": true, "canAttackFlyingUnits": false, "canAttackUnderwaterUnits": false },
                    { "name": "aa", "x": 0, "y": 4, "projectile": "aamissile", "delay": 70, "linkDelayWithTurret": "cannon", "canAttackLandUnits": false, "canAttackFlyingUnits": true, "canAttackUnderwaterUnits": false }
                  ],
                  "projectiles": [
                    { "name": "shell", "directDamage": 50, "life": 60, "speed": 6.0 },
                    { "name": "aamissile", "directDamage": 50, "life": 120, "speed": 6.0 }
                  ]
                }
                """,
                "missileShip.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "missileShip", "maxHp": 350, "mass": 2500, "radius": 16, "price": 900, "buildSpeed": 0.001 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "WATER", "moveSpeed": 0.9, "moveAccelerationSpeed": 0.03, "moveDecelerationSpeed": 0.06, "maxTurnSpeed": 2.0, "turnAcceleration": 0.2 },
                  "attack": { "canAttack": true, "turretMultiTargeting": true, "maxAttackRange": 220, "shootDelay": 170, "turretSize": 8, "turretTurnSpeed": 99 },
                  "weapons": [
                    { "name": "missile", "x": 0, "y": 4, "projectile": "sa", "delay": 170, "canAttackLandUnits": true, "canAttackFlyingUnits": true, "canAttackUnderwaterUnits": false },
                    { "name": "torpedo", "x": 0, "y": 4, "projectile": "torp", "delay": 170, "linkDelayWithTurret": "missile", "canAttackLandUnits": false, "canAttackFlyingUnits": false, "canAttackUnderwaterUnits": true }
                  ],
                  "projectiles": [
                    { "name": "sa", "directDamage": 62, "life": 120, "speed": 6.0 },
                    { "name": "torp", "directDamage": 42, "life": 150, "speed": 4.0 }
                  ]
                }
                """,
                "flakTurret.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "antiAirTurretFlak", "maxHp": 2200, "radius": 20, "price": 4600, "buildSpeed": 0.0008,
                    "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1",
                    "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20, "selfRegenRate": 0.05
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "attack": { "canAttack": true, "canAttackLandUnits": false, "canAttackFlyingUnits": true, "maxAttackRange": 260, "shootDelay": 40, "turretSize": 10, "turretTurnSpeed": 12 },
                  "weapons": [
                    { "name": "flak", "x": 0, "y": 2, "projectile": "flakShell", "delay": 40, "canAttackLandUnits": false, "canAttackFlyingUnits": true }
                  ],
                  "projectiles": [
                    { "name": "flakShell", "directDamage": 0, "areaDamage": 80, "areaRadius": 70, "life": 100, "speed": 20.0 }
                  ]
                }
                """,
                "airTarget.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "airDummy", "maxHp": 200, "mass": 500, "radius": 12, "price": 200, "buildSpeed": 0.01 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "AIR", "moveSpeed": 0.0, "targetHeight": 30, "startingHeightOffset": 30 },
                  "attack": { "canAttack": false }
                }
                """,
                "subTarget.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "subDummy", "maxHp": 200, "mass": 1000, "radius": 12, "price": 200, "buildSpeed": 0.01 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "WATER", "moveSpeed": 0.0, "targetHeight": -8, "canDive": true },
                  "attack": { "canAttack": false }
                }
                """,
                "landTarget.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "landDummy", "maxHp": 300, "mass": 1000, "radius": 14, "price": 200, "buildSpeed": 0.01 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 0.0 },
                  "attack": { "canAttack": false }
                }
                """,
            ),
        )

        val scene = Scenario(
            "linked-domain-and-flak",
            mixedWaterLandMap(120, 60),
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            listOf(
                UnitSpawn("ht", "p1", "heavyTank", Position(1800.0, 500.0), 90.0),
                UnitSpawn("gEnemy", "p2", "landDummy", Position(1900.0, 500.0), 270.0),
                UnitSpawn("aEnemy", "p2", "airDummy", Position(1880.0, 520.0), 270.0),
                UnitSpawn("ms", "p1", "missileShip", Position(300.0, 500.0), 90.0),
                UnitSpawn("sEnemy", "p2", "subDummy", Position(400.0, 500.0), 270.0, initialSubmarineSurfaced = false),
                UnitSpawn("flak", "p1", "antiAirTurretFlak", Position(1500.0, 800.0), 0.0),
                UnitSpawn("f1", "p2", "airDummy", Position(1580.0, 800.0), 270.0),
                UnitSpawn("f2", "p2", "airDummy", Position(1615.0, 800.0), 270.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(404, -1, mapOf("ht" to 1L, "gEnemy" to 2L, "aEnemy" to 3L, "ms" to 4L, "sEnemy" to 5L, "flak" to 6L, "f1" to 7L, "f2" to 8L), 20L),
            EconomyContract(mapOf("p1" to 0L, "p2" to 0L)),
        )
        val ctx = openOrFail(scene)
        try {
            val htFiredSteps = mutableListOf<Pair<Long, String?>>()
            var msFiredTorpedo = false
            var msTriedSecondInWindow = false
            for (tick in 0L until 85L) {
                val frame = ctx.advance(Step(tick, 1.0, "sim-tick"))
                for (ev in frame.projectileEvents) {
                    if (ev.kind == "born" && ev.projectile.sourceUnitId == "ht") {
                        htFiredSteps += tick to ev.projectile.sourceWeaponName
                    }
                    if (ev.kind == "born" && ev.projectile.sourceUnitId == "ms") {
                        if (ev.projectile.sourceWeaponName == "torpedo") {
                            if (msFiredTorpedo && tick < 170L) msTriedSecondInWindow = true
                            msFiredTorpedo = true
                        }
                    }
                }
                if (tick == 1L) {
                    assertFalse(msFiredTorpedo && frame.projectileEvents.any { it.kind == "born" && it.projectile.sourceUnitId == "ms" && it.projectile.sourceWeaponName == "missile" })
                }
            }
            assertTrue(htFiredSteps.size == 2 && htFiredSteps[1].first - htFiredSteps[0].first >= 70L,
                "heavyTank linked cannon/aa weapons must share the 70-tick reload cooldown without double-volleying: $htFiredSteps")
            assertTrue(msFiredTorpedo, "missileShip must select underwater torpedo branch for submerged target")
            assertFalse(msTriedSecondInWindow)
            val f1Hp = ctx.observe().units.single { it.unitId == "f1" }.health!!
            val f2Hp = ctx.observe().units.single { it.unitId == "f2" }.health!!
            assertTrue(f1Hp < 200.0 && f2Hp < 200.0, "antiAirTurretFlak airburst splash must damage both f1 ($f1Hp) and nearby f2 ($f2Hp)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `water builderShip builds coastal land turret via explicit +110px buildingRangeBonus`() {
        val pack = loadPackFromFiles(
            mapOf(
                "builderShip.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "builderShip", "maxHp": 500, "mass": 2000, "radius": 16, "price": 500, "buildSpeed": 0.001,
                    "isBuilder": true, "nanoRange": 145, "nanoRepairSpeed": 0.2, "nanoBuildSpeed": 1.0,
                    "buildingRangeBonus": 110, "nanoTurnSpeed": 6.0, "constructionTypes": "coastTurret"
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "WATER", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.04, "moveDecelerationSpeed": 0.08, "maxTurnSpeed": 3.0, "turnAcceleration": 0.2 },
                  "attack": { "canAttack": false }
                }
                """,
                "coastTurret.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "coastTurret", "maxHp": 700, "radius": 20, "price": 500, "buildSpeed": 0.05,
                    "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1",
                    "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 200, "shootDelay": 40, "turretSize": 8, "turretTurnSpeed": 5 },
                  "weapons": [{ "name": "gun", "x": 0, "y": 2, "projectile": "p" }],
                  "projectiles": [{ "name": "p", "directDamage": 40, "life": 60, "speed": 6.0 }]
                }
                """,
            ),
        )
        val ship = pack.units.getValue("builderShip")
        assertEquals(110f, ship.builder!!.buildingRangeBonus)
        assertEquals(6.0f, ship.builder.independentNanoTurnSpeed)

        // Coastline sits at x = 500 (col 25 of 50x50 20px tiles): cols < 25 water, cols >= 25 land.
        // Place builderShip on water at x = 440, target land turret at x = 620 (distance 180px: > 145px base, <= 255px cross-shore!)
        val scene = Scenario(
            "cross-shore-builder-ship",
            mixedWaterLandMap(50, 50),
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.NONE, "B")),
            listOf(UnitSpawn("bship", "p1", "builderShip", Position(440.0, 500.0), 90.0)),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(505, -1, mapOf("bship" to 1L), 10L),
            EconomyContract(mapOf("p1" to 2000L, "p2" to 0L)),
            MaintenanceContract(mapOf("coastTurret" to 500L)),
        )
        val ctx = openOrFail(scene)
        try {
            assertIs<ActionResult.Accepted>(
                ctx.submit(BuildAction("build-coast", "p1", "bship", "coastTurret", Position(620.0, 500.0), "a".repeat(32), ctx.world)),
            )
            var completed = false
            for (tick in 0L until 400L) {
                val frame = ctx.advance(Step(tick, 1.0, "sim-tick"))
                assertTrue(frame.events.none { it.kind == "path-unreachable" }, "Cross-shore builderShip must reach coastal target within 145+110=255px")
                val turret = frame.units.find { it.typeId == "coastTurret" }
                if (turret != null && turret.constructionProgress >= 1f) {
                    completed = true
                    val shipPos = frame.units.single { it.unitId == "bship" }.position
                    val shipCol = MapBounds.cell(shipPos.x, 20, 50)
                    assertTrue(shipCol < 25, "builderShip must stay in water while constructing land coastTurret")
                    break
                }
            }
            assertTrue(completed, "Expected builderShip to construct land turret across shoreline using +110px bonus")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `landFactory T2, antiAir multi-branch tree, and extractorT3 downgrade action_refund enforce anti-exploit invariants`() {
        val pack = loadPackFromFiles(
            mapOf(
                "landFactory.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "landFactory", "maxHp": 1200, "radius": 35, "price": 700, "buildSpeed": 0.001,
                    "isBuilding": true, "footprint": "-1,-1,1,1", "constructionFootprint": "-1,-1,1,3",
                    "productionUnits": "lightTank"
                  },
                  "graphics": { "image": "body.png", "image_back": "back.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "actions": [{ "name": "upgradeT2", "convertTo": "landFactoryT2", "price": 1500, "buildSpeed": 0.1 }]
                }
                """,
                "landFactoryT2.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "landFactoryT2", "maxHp": 1200, "radius": 35, "price": 2200, "buildSpeed": 0.001,
                    "isBuilding": true, "footprint": "-1,-1,1,1", "constructionFootprint": "-1,-1,1,3",
                    "techLevel": 2, "productionUnits": "lightTank"
                  },
                  "graphics": { "image": "body.png", "image_back": "back.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" }
                }
                """,
                "lightTank.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "lightTank", "maxHp": 200, "mass": 1000, "radius": 14, "price": 300, "buildSpeed": 0.01 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 1.0 }
                }
                """,
                "aaT1.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "c_antiAirTurret", "maxHp": 800, "radius": 20, "price": 600, "buildSpeed": 0.001,
                    "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1",
                    "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "attack": { "canAttack": true, "canAttackLandUnits": false, "canAttackFlyingUnits": true, "maxAttackRange": 240, "shootDelay": 60, "turretSize": 8, "turretTurnSpeed": 6 },
                  "weapons": [{ "name": "gun", "x": 0, "y": 2, "projectile": "p" }],
                  "projectiles": [{ "name": "p", "directDamage": 40, "life": 60, "speed": 6.0 }],
                  "actions": [
                    { "name": "upgradeT2", "convertTo": "c_antiAirTurretT2", "price": 1200, "buildSpeed": 0.1 },
                    { "name": "upgradeFlak", "convertTo": "antiAirTurretFlak", "price": 4000, "buildSpeed": 0.1 }
                  ]
                }
                """,
                "aaT2.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "c_antiAirTurretT2", "maxHp": 1400, "radius": 20, "price": 1800, "buildSpeed": 0.0008,
                    "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1",
                    "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20, "techLevel": 2
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "attack": { "canAttack": true, "canAttackLandUnits": false, "canAttackFlyingUnits": true, "maxAttackRange": 320, "shootDelay": 70, "turretSize": 8, "turretTurnSpeed": 6 },
                  "weapons": [{ "name": "gun", "x": 0, "y": 2, "projectile": "p" }],
                  "projectiles": [{ "name": "p", "directDamage": 60, "life": 60, "speed": 6.0 }],
                  "actions": [{ "name": "upgradeT3", "convertTo": "c_antiAirTurretT3", "price": 11000, "buildSpeed": 0.1 }]
                }
                """,
                "aaT3.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "c_antiAirTurretT3", "maxHp": 3900, "radius": 20, "price": 12800, "buildSpeed": 0.0008,
                    "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1",
                    "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20, "techLevel": 3, "selfRegenRate": 0.05
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "attack": { "canAttack": true, "canAttackLandUnits": false, "canAttackFlyingUnits": true, "maxAttackRange": 400, "shootDelay": 70, "turretSize": 8, "turretTurnSpeed": 6 },
                  "weapons": [{ "name": "gun", "x": 0, "y": 2, "projectile": "p" }],
                  "projectiles": [{ "name": "p", "directDamage": 200, "life": 60, "speed": 6.0 }]
                }
                """,
                "aaFlak.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "antiAirTurretFlak", "maxHp": 2200, "radius": 20, "price": 4600, "buildSpeed": 0.0008,
                    "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1",
                    "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20, "techLevel": 2
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "attack": { "canAttack": true, "canAttackLandUnits": false, "canAttackFlyingUnits": true, "maxAttackRange": 200, "shootDelay": 160, "turretSize": 8, "turretTurnSpeed": 6 },
                  "weapons": [{ "name": "flak", "x": 0, "y": 2, "projectile": "flakShell" }],
                  "projectiles": [{ "name": "flakShell", "directDamage": 0, "areaDamage": 80, "areaRadius": 70, "life": 120, "speed": 20.0 }]
                }
                """,
                "extractorT3.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "extractorT3", "maxHp": 1100, "radius": 20, "price": 6100, "buildSpeed": 0.001,
                    "isBuilding": true, "footprint": "0,0,0,0", "constructionFootprint": "0,0,0,0",
                    "buildingToFootprintOffsetX": 10, "buildingToFootprintOffsetY": 10, "placeOnlyOnResPool": true,
                    "generation_credits": 28, "generation_delay": 40, "techLevel": 3
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "actions": [
                    { "name": "overclock", "convertTo": "extractorT3_overclocked", "price": 8000, "buildSpeed": 0.1 },
                    { "name": "reinforce", "convertTo": "extractorT3_reinforced", "price": 3000, "buildSpeed": 0.1 }
                  ]
                }
                """,
                "extractorOverclocked.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "extractorT3_overclocked", "maxHp": 1100, "radius": 20, "price": 14100, "buildSpeed": 0.001,
                    "isBuilding": true, "footprint": "0,0,0,0", "constructionFootprint": "0,0,0,0",
                    "buildingToFootprintOffsetX": 10, "buildingToFootprintOffsetY": 10, "placeOnlyOnResPool": true,
                    "generation_credits": 60, "generation_delay": 40, "techLevel": 3
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "actions": [
                    { "name": "refund", "convertTo": "extractorT3", "price": 0, "buildSpeed": 0.1, "addCredits": 4000 }
                  ]
                }
                """,
                "extractorReinforced.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "extractorT3_reinforced", "maxHp": 4700, "radius": 20, "price": 10100, "buildSpeed": 0.001,
                    "isBuilding": true, "footprint": "0,0,0,0", "constructionFootprint": "0,0,0,0",
                    "buildingToFootprintOffsetX": 10, "buildingToFootprintOffsetY": 10, "placeOnlyOnResPool": true,
                    "generation_credits": 28, "generation_delay": 40, "techLevel": 3, "selfRegenRate": 0.1
                  },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "NONE" },
                  "abilities": [{ "name": "shield", "type": "shield", "maximum": 400, "regeneration": 0.25 }],
                  "actions": [
                    { "name": "refund", "convertTo": "extractorT3", "price": 0, "buildSpeed": 0.1, "addResources": "credits=2000" }
                  ]
                }
                """,
            ),
        )
        assertEquals(2000L, pack.units.getValue("extractorT3_reinforced").upgrades!!.actions.single().completionCredits)
        assertEquals(4000L, pack.units.getValue("extractorT3_overclocked").upgrades!!.actions.single().completionCredits)

        val scene = Scenario(
            "upgrades-and-refunds",
            mixedWaterLandMap(50, 50),
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.NONE, "B")),
            listOf(
                UnitSpawn("lf", "p1", "landFactory", Position(600.0, 200.0), 0.0),
                UnitSpawn("aa", "p1", "c_antiAirTurret", Position(700.0, 200.0), 0.0),
                UnitSpawn("ext", "p1", "extractorT3", Position(710.0, 510.0), 0.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(606, -1, mapOf("lf" to 1L, "aa" to 2L, "ext" to 3L), 10L),
            EconomyContract(mapOf("p1" to 25000L, "p2" to 0L)),
        )
        val ctx = openOrFail(scene)
        try {
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("lf-t2", "p1", "lf", "upgradeT2", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("aa-t2", "p1", "aa", "upgradeT2", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("ext-oc", "p1", "ext", "overclock", ctx.world)))
            // Balance = 25000 - 1500 - 1200 - 8000 = 14300
            for (tick in 0L until 12L) ctx.advance(Step(tick, 1.0, "sim-tick"))
            assertEquals("landFactoryT2", ctx.observe().units.single { it.unitId == "lf" }.typeId)
            assertEquals("c_antiAirTurretT2", ctx.observe().units.single { it.unitId == "aa" }.typeId)
            assertEquals("extractorT3_overclocked", ctx.observe().units.single { it.unitId == "ext" }.typeId)

            val beforeRefundBalance = ctx.observePlayer(ctx.world, "p1").balance!!
            // Start refund, advance halfway, then CANCEL -> must NOT grant completionCredits (+4000)!
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("ext-ref-cancel", "p1", "ext", "refund", ctx.world)))
            repeat(5) { i -> ctx.advance(Step(12L + i, 1.0, "sim-tick")) }
            assertIs<ActionResult.Accepted>(ctx.submit(CancelUpgradeAction("cancel-ref", "p1", "ext", "refund", ctx.world)))
            assertEquals(beforeRefundBalance, ctx.observePlayer(ctx.world, "p1").balance,
                "Cancelling action_refund mid-way must refund cost (0) and never leak completionCredits (+4000)")
            assertEquals("extractorT3_overclocked", ctx.observe().units.single { it.unitId == "ext" }.typeId)

            // Queue refund to full completion -> must grant exactly +4000 and restore extractorT3
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("ext-ref-done", "p1", "ext", "refund", ctx.world)))
            repeat(12) { i -> ctx.advance(Step(17L + i, 1.0, "sim-tick")) }
            assertEquals("extractorT3", ctx.observe().units.single { it.unitId == "ext" }.typeId)
            assertEquals(beforeRefundBalance + 4000L, ctx.observePlayer(ctx.world, "p1").balance)
        } finally {
            ctx.close()
        }

        // Anti-exploit validation guard: refund > parent upgrade cost (infinite credit loop) must be rejected!
        val baseOc = pack.units.getValue("extractorT3_overclocked")
        val exploitOc = UnitDefinition(
            baseOc.id, baseOc.className, baseOc.radius, baseOc.displayRadius, baseOc.totalFrames,
            baseOc.imagePath, baseOc.imageScale, baseOc.movement, baseOc.retainedUnconsumed, baseOc.fogOfWarSightRange,
            baseOc.combat, baseOc.durability, baseOc.building, baseOc.production, baseOc.build,
            upgrades = UpgradeProfile(listOf(UpgradeActionProfile("refund", "extractorT3", 0L, 0.1f, completionCredits = 9000L))),
            income = baseOc.income, construction = baseOc.construction, techLevel = baseOc.techLevel,
        )
        val exploitResult = SimulationContext.initialize(scene.copy(unitDefinitions = scene.unitDefinitions + (exploitOc.id to exploitOc)))
        if (exploitResult is InitResult.Accepted) exploitResult.context.close()
        assertEquals("unsupported-upgrade", assertIs<InitResult.Rejected>(exploitResult).error.code)
    }

    @Test
    fun `upgrade graph rejects multi-path positive-profit SCC cycles, direct-build reclaim arbitrage, and multi-edge bypass`() {
        val baseScene = UpgradeTestContent.scenario()
        val template = baseScene.unitDefinitions.getValue("c_turret_t2_gun")
        fun node(id: String, price: Long, actions: List<UpgradeActionProfile>): UnitDefinition = UnitDefinition(
            id, template.className, template.radius, template.displayRadius, template.totalFrames,
            template.imagePath, template.imageScale, template.movement, template.retainedUnconsumed,
            template.fogOfWarSightRange, template.combat, template.durability, template.building,
            upgrades = actions.takeIf { it.isNotEmpty() }?.let(::UpgradeProfile),
            construction = ConstructionProfile(price, 0.001f),
            techLevel = 1,
        )

        // 1. 7-node multi-path SCC where prefix A1/P1 (+1000) masks positive-profit loop A2->B->Y->P2->Q->A2 (+480)
        val sccDefs = mapOf(
            "A1" to node("A1", 1000L, listOf(UpgradeActionProfile("toB", "B", 1000L, 0.1f))),
            "A2" to node("A2", 10L, listOf(UpgradeActionProfile("toB", "B", 10L, 0.1f))),
            "B" to node("B", 2000L, listOf(UpgradeActionProfile("toY", "Y", 0L, 0.1f, completionCredits = 500L))),
            "Y" to node("Y", 1000L, listOf(
                UpgradeActionProfile("toP1", "P1", 1000L, 0.1f),
                UpgradeActionProfile("toP2", "P2", 10L, 0.1f),
            )),
            "P1" to node("P1", 1000L, listOf(UpgradeActionProfile("toQ", "Q", 0L, 0.1f))),
            "P2" to node("P2", 10L, listOf(UpgradeActionProfile("toQ", "Q", 0L, 0.1f))),
            "Q" to node("Q", 10L, listOf(
                UpgradeActionProfile("toA1", "A1", 0L, 0.1f),
                UpgradeActionProfile("toA2", "A2", 0L, 0.1f),
            )),
        )
        val sccRes = SimulationContext.initialize(baseScene.copy(unitDefinitions = sccDefs, units = emptyList()))
        if (sccRes is InitResult.Accepted) sccRes.context.close()
        assertEquals("unsupported-upgrade", assertIs<InitResult.Rejected>(sccRes).error.code)

        // 2. Non-cyclic direct-build turret (price=100) -> action_refund (+5000) -> baseTarget reclaim arbitrage
        val directArbitrage = mapOf(
            "baseTarget" to node("baseTarget", 1000L, emptyList()),
            "cheapBuilder" to node("cheapBuilder", 100L, listOf(
                UpgradeActionProfile("refund", "baseTarget", 0L, 0.1f, completionCredits = 5000L),
            )),
        )
        val directRes = SimulationContext.initialize(baseScene.copy(unitDefinitions = directArbitrage, units = emptyList()))
        if (directRes is InitResult.Accepted) directRes.context.close()
        assertEquals("unsupported-upgrade", assertIs<InitResult.Rejected>(directRes).error.code)

        // 3. Duplicate reverse refund edges must not slip past singleOrNull check
        val dupDefs = mapOf(
            "root" to node("root", 1000L, listOf(UpgradeActionProfile("up", "child", 200L, 0.1f))),
            "child" to node("child", 1200L, listOf(
                UpgradeActionProfile("ref1", "root", 0L, 0.1f, completionCredits = 100L),
                UpgradeActionProfile("ref2", "root", 0L, 0.1f, completionCredits = 900L),
            )),
        )
        val dupRes = SimulationContext.initialize(baseScene.copy(unitDefinitions = dupDefs, units = emptyList()))
        if (dupRes is InitResult.Accepted) dupRes.context.close()
        assertEquals("unsupported-upgrade", assertIs<InitResult.Rejected>(dupRes).error.code)
    }

    @Test
    fun `three-hop exclusive linkDelayWithTurret propagates shared cooldown across all hops and rejects partial overlap`() {
        val pack = loadPackFromFiles(
            mapOf(
                "chainUnit.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "chainUnit", "maxHp": 1000, "mass": 5000, "radius": 20, "price": 1000, "buildSpeed": 0.001 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 1.0 },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "canAttackFlyingUnits": true, "canAttackUnderwaterUnits": true, "maxAttackRange": 250, "shootDelay": 50, "turretSize": 10, "turretTurnSpeed": 10 },
                  "weapons": [
                    { "name": "w1", "x": 0, "y": 5, "projectile": "shell", "delay": 50, "canAttackLandUnits": true, "canAttackFlyingUnits": false, "canAttackUnderwaterUnits": false },
                    { "name": "w2", "x": 0, "y": 5, "projectile": "shell", "delay": 50, "linkDelayWithTurret": "w1", "canAttackLandUnits": false, "canAttackFlyingUnits": true, "canAttackUnderwaterUnits": false },
                    { "name": "w3", "x": 0, "y": 5, "idleDir": 180, "projectile": "shell", "delay": 50, "linkDelayWithTurret": "w2", "canAttackLandUnits": false, "canAttackFlyingUnits": false, "canAttackUnderwaterUnits": true }
                  ],
                  "projectiles": [{ "name": "shell", "directDamage": 20, "life": 60, "speed": 15 }]
                }
                """,
                "surfaceTarget.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "surfaceTarget", "maxHp": 500, "mass": 1000, "radius": 14, "price": 500, "buildSpeed": 0.001 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 0.0 }
                }
                """,
                "subTarget.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "subTarget", "maxHp": 500, "mass": 1000, "radius": 14, "price": 500, "buildSpeed": 0.001 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "WATER", "moveSpeed": 0.5, "canDive": true, "submergedHeight": -8, "surfaceHeight": 1 }
                }
                """,
                "surfaceExplicitNoDive.json" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "surfaceExplicitNoDive", "maxHp": 500, "mass": 1000, "radius": 14, "price": 500, "buildSpeed": 0.001 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "WATER", "moveSpeed": 0.5, "canDive": false, "targetHeight": -8 }
                }
                """,
            ),
        )
        // Advisory 3 check: explicit canDive=false overrides negative targetHeight
        assertFalse(SubmarineMotion.isSubmersible(pack.units.getValue("surfaceExplicitNoDive")))

        val scene = Scenario(
            "three-hop-link",
            mixedWaterLandMap(40, 40),
            pack.units,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            listOf(
                UnitSpawn("actor", "p1", "chainUnit", Position(420.0, 500.0), 90.0),
                UnitSpawn("landEnemy", "p2", "surfaceTarget", Position(520.0, 500.0), 270.0),
                UnitSpawn("subEnemy", "p2", "subTarget", Position(340.0, 500.0), 90.0, initialSubmarineSurfaced = false),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(707, -1, mapOf("actor" to 1L, "landEnemy" to 2L, "subEnemy" to 3L), 10L),
            EconomyContract(mapOf("p1" to 0L, "p2" to 0L)),
        )
        val ctx = openOrFail(scene)
        try {
            val frame = ctx.advance(Step(0, 1.0, "sim-tick"))
            val actorShots = frame.projectileEvents.filter { it.kind == "born" && it.projectile.sourceUnitId == "actor" }
            assertEquals(1, actorShots.size, "3-hop exclusive link chain must prevent w1 (land) and grandchild w3 (sub) double volley")
            val w1 = frame.combat!!.weapons.single { it.unitId == "actor" && it.weaponName == "w1" }
            val w2 = frame.combat.weapons.single { it.unitId == "actor" && it.weaponName == "w2" }
            val w3 = frame.combat.weapons.single { it.unitId == "actor" && it.weaponName == "w3" }
            assertEquals(49.0, w1.cooldown)
            assertEquals(49.0, w2.cooldown)
            assertEquals(49.0, w3.cooldown)
        } finally {
            ctx.close()
        }

        // Partial domain overlap (< 9000) in a linked weapon component must be rejected in ScenarioValidation
        val chain = pack.units.getValue("chainUnit")
        val partialWeapons = chain.combat!!.namedWeapons!!.ordered.let { list ->
            listOf(
                list[0].copy(canAttackLandUnits = true, canAttackFlyingUnits = true, canAttackUnderwaterUnits = false),
                list[1].copy(canAttackLandUnits = false, canAttackFlyingUnits = true, canAttackUnderwaterUnits = true),
            )
        }
        val badChain = UnitDefinition(
            chain.id, chain.className, chain.radius, chain.displayRadius, chain.totalFrames,
            chain.imagePath, chain.imageScale, chain.movement, chain.retainedUnconsumed, chain.fogOfWarSightRange,
            chain.combat.copy(namedWeapons = WeaponCatalog(partialWeapons)),
        )
        val partialRes = SimulationContext.initialize(scene.copy(
            unitDefinitions = scene.unitDefinitions + (badChain.id to badChain),
            units = scene.units.take(2),
        ))
        if (partialRes is InitResult.Accepted) partialRes.context.close()
        assertEquals("unsupported-combat", assertIs<InitResult.Rejected>(partialRes).error.code)
    }
}
