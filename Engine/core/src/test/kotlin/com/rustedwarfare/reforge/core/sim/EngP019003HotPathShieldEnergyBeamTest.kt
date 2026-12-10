package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.runtime.*

class EngP019003HotPathShieldEnergyBeamTest {
    private fun simSourceDir(): Path {
        val candidateRoots = listOf(Path.of(""), Path.of(".."), Path.of("../.."))
        return candidateRoots
            .map { it.toAbsolutePath().normalize().resolve("Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim") }
            .first { Files.isDirectory(it) }
    }

    private fun testAsset(): Path {
        val candidateRoots = listOf(Path.of(""), Path.of(".."), Path.of("../.."))
        return candidateRoots
            .map { it.toAbsolutePath().normalize().resolve("SimulationTest/public/inputs/build-economy/factory/units/landFactory.properties") }
            .firstOrNull { Files.isRegularFile(it) }
            ?: candidateRoots
                .map { it.toAbsolutePath().normalize().resolve("Engine/core/src/main/resources/content/reforge-core/pack.json") }
                .first { Files.isRegularFile(it) }
    }

    private fun largePlainMap(widthTiles: Int = 200, heightTiles: Int = 200): MapDefinition = MapDefinition(
        widthTiles = widthTiles,
        heightTiles = heightTiles,
        tileWidth = 20,
        tileHeight = 20,
        tileSets = emptyList(),
        groundGids = IntArray(widthTiles * heightTiles) { 1 },
        blocking = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
        waterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
        hoverBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
        overCliffBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
        overCliffWaterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
        resourcePoolsOverride = BooleanArray(widthTiles * heightTiles) { idx ->
            (idx % widthTiles == 30) && (idx / widthTiles == 30)
        },
        waterCellsOverride = BooleanArray(widthTiles * heightTiles) { false },
        nativeLiquidCellsOverride = BooleanArray(widthTiles * heightTiles) { false },
    )

    private fun makeMultiWeaponShooter(
        id: String,
        asset: Path,
        range: Double = 260.0,
        delay: Double = 20.0,
        energy: EnergyProfile? = null,
        shield: ShieldProfile? = null,
        pointDefense: PointDefenseProfile? = null,
        beam: BeamProfile? = null,
    ): UnitDefinition {
        val shot = ProjectileProfile(
            directDamage = if (beam != null) 40.0 else 15.0,
            life = if (beam != null) 21.0 else 120.0,
            speed = if (beam != null) 15.0 else 6.0,
            instant = beam != null,
            beam = beam,
            instantReuseLast = beam != null,
        )
        val named = NamedWeaponDefinition(
            name = "1",
            projectileName = "main",
            projectile = shot,
            mount = TurretMount(0.0, 4.0),
            shootDelay = delay,
            turretSize = 10.0,
            turnSpeed = 8.0,
            turnAcceleration = 0.5,
            imagePath = null,
            imageScale = 1.0,
            warmup = if (beam != null) 4.0 else 0.0,
        )
        val combat = CombatProfile(
            maxHp = 600.0,
            attackRange = range,
            shootDelay = delay,
            turretSize = 10.0,
            turretTurnSpeed = 8.0,
            turretTurnAcceleration = 0.5,
            projectile = shot,
            turretImagePath = null,
            deadImagePath = null,
            turretImageScale = 1.0,
            namedWeapons = WeaponCatalog(listOf(named)),
        )
        return UnitDefinition(
            id = id,
            className = "CustomUnitMetadata",
            radius = 16.0,
            displayRadius = 16.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.HOVER, 1.0, 0.08, 0.08, 4.0, 0.25, false, false, hover = HoverProfile()),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 18,
            combat = combat,
            durability = DurabilityProfile(600.0, null),
            pointDefense = pointDefense,
            shield = shield,
            energy = energy,
        )
    }

    private fun openOrFail(scenario: Scenario): SimulationContext {
        val result = SimulationContext.initialize(scenario)
        return assertIs<InitResult.Accepted>(result, "SimulationContext.initialize failed: $result").context
    }

    @Test
    fun `hotpath static audit passes and 300 multi-weapon units with 200 projectiles preserve fork parity`() {
        val combatSimSource = Files.readString(simSourceDir().resolve("combat/CombatSimulation.kt"))
        assertFalse(
            Regex("""projectiles\.filter\s*\{[^}]*\.beam""").containsMatchIn(combatSimSource),
            "CombatSimulation must not linearly scan projectiles for beams via projectiles.filter",
        )
        assertFalse("players.associate" in combatSimSource, "CombatSimulation must use cached teamsByPlayer instead of per-tick players.associate")
        assertFalse("players.single" in combatSimSource, "CombatSimulation must not allocate/scan via players.single inside combat loops")
        assertFalse("projectiles.remove(" in combatSimSource, "CombatSimulation must compact retired projectiles in a single pass instead of ArrayList.remove")

        val asset = testAsset()
        val pdProfile = PointDefenseProfile(
            range = 120.0,
            muzzleOffsetX = 0.0,
            muzzleOffsetY = 0.0,
            recharge = 0.005f,
            cost = 0.4f,
            initialEnergy = 1f,
            authored = true,
        )
        val shooterDef = makeMultiWeaponShooter("hotShooter", asset, range = 1200.0, delay = 5.0, pointDefense = pdProfile)
        val beam = BeamProfile(asset, asset, asset)
        val beamDef = makeMultiWeaponShooter("hotBeam", asset, range = 1200.0, delay = 8.0, beam = beam)
        val spawns = ArrayList<UnitSpawn>(300)
        val objectIds = LinkedHashMap<String, Long>(300)
        var nextId = 10L
        for (i in 0 until 150) {
            val row = i / 15
            val col = i % 15
            val p1Id = "u1_$i"
            val p2Id = "u2_$i"
            val p1Type = if (i % 10 == 0) "hotBeam" else "hotShooter"
            spawns += UnitSpawn(p1Id, "p1", p1Type, Position(200.0 + col * 30.0, 500.0 + row * 90.0), 90.0)
            spawns += UnitSpawn(p2Id, "p2", "hotShooter", Position(950.0 + col * 30.0, 500.0 + row * 90.0), 270.0)
            objectIds[p1Id] = nextId++
            objectIds[p2Id] = nextId++
        }
        val scenario = Scenario(
            "hotpath-300-units",
            largePlainMap(),
            mapOf("hotShooter" to shooterDef, "hotBeam" to beamDef),
            listOf(Player("p1", PlayerControl.LOCAL, "teamA"), Player("p2", PlayerControl.NONE, "teamB")),
            spawns,
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(4242, -1, objectIds, nextId + 1L),
        )
        val context = openOrFail(scenario)
        try {
            for (tick in 0L until 18L) {
                context.advance(Step(tick, 1.0, "sim-tick"))
            }
            assertTrue(context.currentStepState.projectiles.count { !it.beam } >= 200,
                "Expected >= 200 active in-flight projectiles across 300-unit engagement")
            assertTrue(context.currentStepState.activeBeamsBySource.isNotEmpty(),
                "Expected activeBeamsBySource index to track live beams")

            val forked = context.currentStepState.fork(PathSearchRollback())
            assertEquals(context.currentStepState.activeBeamsBySource.keys, forked.activeBeamsBySource.keys)
            for ((unitId, originalMap) in context.currentStepState.activeBeamsBySource) {
                val forkedMap = assertNotNull(forked.activeBeamsBySource[unitId])
                assertNotSame(originalMap, forkedMap)
                for ((weaponName, origProj) in originalMap) {
                    val forkedProj = assertNotNull(forkedMap[weaponName])
                    assertNotSame(origProj, forkedProj)
                    assertEquals(origProj.objectId, forkedProj.objectId)
                    assertEquals(origProj.targetUnitId, forkedProj.targetUnitId)
                }
            }
            assertNull(forked.interceptableIndex, "Forked step must drop parent spatial index cache and rebuild cleanly")
            assertTrue(forked.interceptableDirty)
            // Mutate parent step beams and confirm forked state stays isolated
            context.currentStepState.activeBeamsBySource.values.first().values.first().alive = false
            assertTrue(forked.activeBeamsBySource.values.first().values.first().alive)

            // Also verify rollback determinism via SimulationContext when objectId overflows mid-step
            val overflowScenario = scenario.copy(
                units = spawns.take(6),
                combatContract = CombatContract(
                    4242, -1,
                    spawns.take(6).associate { it.unitId to objectIds.getValue(it.unitId) },
                    Long.MAX_VALUE - 2L,
                ),
            )
            val rollbackCtx = openOrFail(overflowScenario)
            try {
                var rolledBack = false
                for (tick in 0L until 40L) {
                    val before = rollbackCtx.observe()
                    try {
                        rollbackCtx.advance(Step(tick, 1.0, "sim-tick"))
                    } catch (_: ArithmeticException) {
                        rolledBack = true
                        assertSame(before, rollbackCtx.observe())
                        assertTrue(rollbackCtx.currentStepState.activeBeamsBySource.values.flatMap { it.values }.all { it.alive })
                        break
                    }
                }
                assertTrue(rolledBack, "Expected overflow rollback test to trigger deterministic state restore")
            } finally {
                rollbackCtx.close()
            }
            // Verify huge PD range / extreme coordinate queries finish instantaneously and deterministically
            val edgeIndex = InterceptableProjectileIndex()
            val edgeUnits = context.currentStepState.units
            val firstShooter = edgeUnits.values.first { it.ownerPlayerId == "p1" }
            val enemyTarget = edgeUnits.values.first { it.ownerPlayerId == "p2" }
            val oldShot = MutableProjectile(990001L, enemyTarget.unitId, firstShooter.unitId,
                Position(450.0, 500.0), 0.0, 20.0, Position(0.0, 0.0), 0f, 10.0, 10.0, 0.0, age = 10f)
            val newShot = MutableProjectile(990002L, enemyTarget.unitId, firstShooter.unitId,
                Position(455.0, 500.0), 0.0, 20.0, Position(0.0, 0.0), 0f, 10.0, 10.0, 0.0, age = 10f)
            edgeIndex.rebuild(listOf(oldShot, newShot))
            val teams = mapOf("p1" to "teamA", "p2" to "teamB")
            assertSame(oldShot, edgeIndex.findTarget(firstShooter, firstShooter.position, 1.0e150, edgeUnits, teams))
            assertNull(edgeIndex.findTarget(firstShooter, Position(-1.0e150, -1.0e150), 500.0, edgeUnits, teams))
        } finally {
            context.close()
        }
    }

    @Test
    fun `universal shields work on combat units, buildings, upgraded extractors, and directional display decay`() {
        val asset = testAsset()
        val shooter = UnitDefinition(
            id = "shieldBreaker",
            className = "CustomUnitMetadata",
            radius = 15.0,
            displayRadius = 15.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.LAND, 0.0, 0.0, 0.0, 3.0, 0.2, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 18,
            combat = CombatProfile(
                maxHp = 400.0,
                attackRange = 240.0,
                shootDelay = 30.0,
                turretSize = 8.0,
                turretTurnSpeed = 8.0,
                turretTurnAcceleration = 0.5,
                projectile = ProjectileProfile(directDamage = 60.0, life = 40.0, speed = 25.0),
                turretImagePath = null,
                deadImagePath = null,
                turretImageScale = 1.0,
            ),
            durability = DurabilityProfile(400.0, null),
        )
        val shieldedTank = shooter.copyId(
            newId = "shieldedTank",
            combat = null,
            shield = ShieldProfile(100f, 0.5f, directional = true),
            shieldImagePath = asset,
        )
        val shieldedTurret = UnitDefinition(
            id = "shieldedFlakTurret",
            className = "CustomUnitMetadata",
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 18,
            durability = DurabilityProfile(500.0, null),
            building = BuildingProfile(BuildingFootprint(0, 0, 1, 1), anchor = FootprintAnchor(20f, 20f)),
            construction = ConstructionProfile(500L, 0.002f),
            combat = shooter.combat!!.copy(maxHp = 500.0, attackRange = 10.0),
            shield = ShieldProfile(100f, 0.5f, directional = true),
            shieldImagePath = asset,
        )
        val extractorT2 = UnitDefinition(
            id = "extractorT2",
            className = "CustomUnitMetadata",
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            building = BuildingProfile(BuildingFootprint(0, 0, 0, 0), anchor = FootprintAnchor(10f, 10f), requiresResourcePool = true),
            construction = ConstructionProfile(1200L, 0.002f),
            income = IncomeProfile(10f, 18f),
            upgrades = UpgradeProfile(listOf(UpgradeActionProfile("upgrade", "extractorT3_reinforced", 2000L, 0.01f))),
            techLevel = 2,
            durability = DurabilityProfile(800.0, null),
        )
        val extractorT3 = UnitDefinition(
            id = "extractorT3_reinforced",
            className = "CustomUnitMetadata",
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            building = BuildingProfile(BuildingFootprint(0, 0, 0, 0), anchor = FootprintAnchor(10f, 10f), requiresResourcePool = true),
            construction = ConstructionProfile(3200L, 0.002f),
            income = IncomeProfile(10f, 28f),
            techLevel = 3,
            durability = DurabilityProfile(1400.0, null),
            shield = ShieldProfile(400f, 0.25f, directional = false),
            shieldImagePath = asset,
        )
        assertTrue(shieldedTank.shield!!.directional)
        assertTrue(shieldedTurret.shield!!.directional)

        val baseScene = CombatTestContent.scenario().copy(
            map = largePlainMap(60, 60),
            unitDefinitions = mapOf(
                shooter.id to shooter,
                shieldedTank.id to shieldedTank,
                shieldedTurret.id to shieldedTurret,
                extractorT2.id to extractorT2,
                extractorT3.id to extractorT3,
            ),
            players = listOf(Player("p1", PlayerControl.LOCAL, "teamA"), Player("p2", PlayerControl.LOCAL, "teamB")),
            units = listOf(
                UnitSpawn("atk", "p2", shooter.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("tankTarget", "p1", shieldedTank.id, Position(300.0, 200.0), 270.0),
                UnitSpawn("turretTarget", "p1", shieldedTurret.id, Position(300.0, 320.0), 0.0),
                UnitSpawn("ext", "p1", extractorT2.id, Position(610.0, 610.0), 0.0),
            ),
            combatContract = CombatContract(99, -1, mapOf("atk" to 1L, "tankTarget" to 2L, "turretTarget" to 3L, "ext" to 4L), 10L),
            economyContract = EconomyContract(mapOf("p1" to 5000L, "p2" to 0L)),
        )
        val context = openOrFail(baseScene)
        try {
            val upgRes = context.submit(UpgradeAction("upg-ext", "p1", "ext", "upgrade", context.world))
            assertIs<ActionResult.Accepted>(upgRes, "Upgrade failed: $upgRes")
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("focus-turret", "p2", "atk", "turretTarget", context.world)))
            var frame = context.observe()
            var turretHitSeen = false
            for (tick in 0L until 130L) {
                frame = context.advance(Step(tick, 1.0, "sim-tick"))
                val turret = frame.units.single { it.unitId == "turretTarget" }
                if (turret.shield!!.current < 100f && !turretHitSeen) {
                    turretHitSeen = true
                    assertEquals(500.0, turret.health, "Shielded defense building must absorb damage before HP drops")
                    assertTrue(turret.shield.displayDamage > 0f)
                }
            }
            assertTrue(turretHitSeen, "Expected shielded building to take shield hit")
            val extUnit = frame.units.single { it.unitId == "ext" }
            assertEquals("extractorT3_reinforced", extUnit.typeId)
            val extShield = assertNotNull(extUnit.shield)
            assertEquals(400f, extShield.maximum)
            assertTrue(extShield.current > 0f)
        } finally {
            context.close()
        }
    }

    @Test
    fun `universal energy supports full-recharge lock vs partial firing, shared PD drain, and non-afterburn air death`() {
        val asset = testAsset()
        val lockShooter = makeMultiWeaponShooter(
            id = "lockPoolShooter",
            asset = asset,
            delay = 2.0,
            energy = EnergyProfile(maximum = 1.5f, regeneration = 0.05f, rechargingRegeneration = 0.1f, needsFullRecharge = true),
            pointDefense = PointDefenseProfile(
                range = 200.0,
                muzzleOffsetX = 0.0,
                muzzleOffsetY = 0.0,
                recharge = 0.5f,
                cost = 0.25f,
                authored = true,
                energyUsage = 0.4f,
            ),
        ).let {
            val baseCombat = it.combat!!
            val w = baseCombat.namedWeapons!!.ordered.single().copy(energyUsage = 0.5f)
            it.copyCombat(baseCombat.copy(energyUsage = 0.5f, namedWeapons = WeaponCatalog(listOf(w))))
        }
        val partialShooter = makeMultiWeaponShooter(
            id = "partialPoolShooter",
            asset = asset,
            delay = 2.0,
            energy = EnergyProfile(maximum = 2.0f, regeneration = 0.15f, rechargingRegeneration = 0.15f, needsFullRecharge = false),
        ).let {
            val baseCombat = it.combat!!
            val w = baseCombat.namedWeapons!!.ordered.single().copy(energyUsage = 0.6f)
            it.copyCombat(baseCombat.copy(energyUsage = 0.6f, namedWeapons = WeaponCatalog(listOf(w))))
        }
        val enemyMissileThrower = makeMultiWeaponShooter("enemyThrower", asset, range = 300.0, delay = 5.0)
        val fireBeeLikeAir = UnitDefinition(
            id = "fireBeeLike",
            className = "CustomUnitMetadata",
            radius = 12.0,
            displayRadius = 12.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(
                MovementType.AIR, 1.5, 0.05, 0.05, 2.0, 0.1,
                slidingMode = true, ignoringBody = true, reverseSpeedPercentage = 0.0,
                flight = FlightProfile(30.0, 0.0, 0.0, 1.0),
            ),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 18,
            authoredAirCombat = true,
            combat = lockShooter.combat!!.copy(maxHp = 50.0, energyUsage = 0f, namedWeapons = null, projectile = ProjectileProfile(5.0, 30.0, 8.0)),
            durability = DurabilityProfile(50.0, null),
            energy = EnergyProfile(maximum = 4f, regeneration = 0.05f, rechargingRegeneration = 0.05f, needsFullRecharge = false),
        )

        val scenario = Scenario(
            "energy-co-pool",
            largePlainMap(80, 80),
            mapOf(
                lockShooter.id to lockShooter,
                partialShooter.id to partialShooter,
                enemyMissileThrower.id to enemyMissileThrower,
                fireBeeLikeAir.id to fireBeeLikeAir,
            ),
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.NONE, "B")),
            listOf(
                UnitSpawn("locked", "p1", lockShooter.id, Position(300.0, 300.0), 90.0),
                UnitSpawn("partial", "p1", partialShooter.id, Position(300.0, 500.0), 90.0),
                UnitSpawn("enemyA", "p2", enemyMissileThrower.id, Position(450.0, 300.0), 270.0),
                UnitSpawn("enemyB", "p2", enemyMissileThrower.id, Position(450.0, 500.0), 270.0),
                UnitSpawn("bee", "p1", fireBeeLikeAir.id, Position(300.0, 700.0), 90.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            null,
            CombatContract(77, -1, mapOf("locked" to 1L, "partial" to 2L, "enemyA" to 3L, "enemyB" to 4L, "bee" to 5L), 10L),
        )
        val context = openOrFail(scenario)
        try {
            var lockEnteredRecharge = false
            var lockedShotDuringRecharge = false
            var lockedResumedAfterFull = false
            var prevLockState = context.observe().units.single { it.unitId == "locked" }.energy!!
            val partialFireTicks = mutableListOf<Long>()
            for (tick in 0L until 45L) {
                val frame = context.advance(Step(tick, 1.0, "sim-tick"))
                val lockEnergy = assertNotNull(frame.units.single { it.unitId == "locked" }.energy)
                val firedLocked = frame.events.any { it.unitId == "locked" && (it.kind == "projectile-fired" || it.kind == "point-defense-fired") }
                if (prevLockState.recharging && prevLockState.current + 0.1f < 1.5f && firedLocked) {
                    lockedShotDuringRecharge = true
                }
                if (lockEnergy.recharging) lockEnteredRecharge = true
                else if (lockEnteredRecharge && firedLocked) lockedResumedAfterFull = true
                prevLockState = lockEnergy
                if (frame.events.any { it.unitId == "partial" && it.kind == "projectile-fired" }) {
                    partialFireTicks += tick
                }
            }
            assertTrue(lockEnteredRecharge, "Expected lockPoolShooter to hit recharging state")
            assertFalse(lockedShotDuringRecharge, "needsFullRecharge=true must forbid firing/PD while recharging")
            assertTrue(lockedResumedAfterFull, "Expected lockPoolShooter to resume firing once back to 100%")
            assertTrue(partialFireTicks.size >= 4, "needsFullRecharge=false should keep firing on partial recharge without locking to 100%: $partialFireTicks")

            // Verify non-afterburn AIR energy unit does not use AaBeamGunship corpse glide or FlightFallPose
            assertNull(context.observe().units.single { it.unitId == "bee" }.flightPose?.fall)
            val beeUnit = context.currentStepState.units.getValue("bee")
            val heightBefore = beeUnit.height
            beeUnit.health = 0.0
            AaBeamGunship.advanceCorpse(beeUnit, scenario.map, 1.0)
            assertEquals(heightBefore, beeUnit.height, "Non-afterburn AIR unit must not run AaBeamGunship corpse glide")
        } finally {
            context.close()
        }
    }

    @Test
    fun `burst laserEffect beam, single-instance continuous instantReuseLast arc beam, and lightning multipliers`() {
        val asset = testAsset()
        val beam = BeamProfile(asset, asset, asset)
        // c_laserTank: warmup 60, shootDelay 300, instant = true, laserEffect = true, beam = null, instantReuseLast = true
        val laserProj = ProjectileProfile(
            directDamage = 350.0,
            life = 10.0,
            speed = 1.0,
            instant = true,
            laserEffect = true,
            instantReuseLast = true,
        )
        val laserTank = UnitDefinition(
            id = "c_laserTank_proto",
            className = "CustomUnitMetadata",
            radius = 16.0,
            displayRadius = 16.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.LAND, 0.8, 0.05, 0.05, 3.0, 0.2, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 18,
            combat = CombatProfile(
                maxHp = 600.0,
                attackRange = 200.0,
                shootDelay = 300.0,
                turretSize = 10.0,
                turretTurnSpeed = 8.0,
                turretTurnAcceleration = 0.5,
                projectile = laserProj,
                turretImagePath = null,
                deadImagePath = null,
                turretImageScale = 1.0,
                namedWeapons = WeaponCatalog(listOf(
                    NamedWeaponDefinition(
                        "1", "laser", laserProj, TurretMount(0.0, 5.0), 300.0, 10.0, 8.0, 0.5, null, 1.0,
                        warmup = 60.0,
                    ),
                )),
            ),
            durability = DurabilityProfile(600.0, null),
        )
        // experimentalHoverTank: beam != null, instantReuseLast = true, speed = 0.0, warmup = 8, shootDelay = 8, life = 21
        val arcProj = ProjectileProfile(
            directDamage = 120.0,
            life = 21.0,
            speed = 0.0,
            instant = true,
            beam = beam,
            instantReuseLast = true,
        )
        val arcTank = laserTank.copyId("hoverArc_proto", combat = laserTank.combat!!.copy(
            shootDelay = 8.0,
            projectile = arcProj,
            namedWeapons = WeaponCatalog(listOf(
                NamedWeaponDefinition("1", "arc", arcProj, TurretMount(0.0, 4.0), 8.0, 10.0, 8.0, 0.5, null, 1.0, warmup = 8.0),
            )),
        ))
        // Lightning multiplier weapon: shieldDamage = 2.0, buildingDamage = 0.5
        val lightningProj = ProjectileProfile(
            directDamage = 100.0,
            life = 10.0,
            speed = 15.0,
            instant = true,
            beam = beam,
            lightning = true,
            damageModifiers = ProjectileDamageModifiers(shieldDamage = 2.0, building = 0.5),
        )
        val lightningTank = laserTank.copyId("lightning_proto", combat = laserTank.combat.copy(
            shootDelay = 30.0,
            projectile = lightningProj,
            namedWeapons = null,
        ))
        val shieldedDummy = UnitDefinition(
            id = "shieldDummy",
            className = "CustomUnitMetadata",
            radius = 16.0,
            displayRadius = 16.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.LAND, 0.6, 0.05, 0.05, 3.0, 0.2, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            durability = DurabilityProfile(1000.0, null),
            shield = ShieldProfile(300f, 0f),
        )
        val buildingDummy = UnitDefinition(
            id = "buildingDummy",
            className = "CustomUnitMetadata",
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            durability = DurabilityProfile(1000.0, null),
            building = BuildingProfile(BuildingFootprint(0, 0, 1, 1), anchor = FootprintAnchor(20f, 20f)),
        )

        // 1) c_laserTank warmup 60 -> fires once at ~tick 60
        val laserScene = CombatTestContent.scenario().copy(
            map = largePlainMap(60, 60),
            unitDefinitions = mapOf(laserTank.id to laserTank, shieldedDummy.id to shieldedDummy),
            units = listOf(
                UnitSpawn("laser", "p1", laserTank.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("victim", "p2", shieldedDummy.id, Position(300.0, 200.0), 270.0),
            ),
            combatContract = CombatContract(11, -1, mapOf("laser" to 1L, "victim" to 2L), 10L),
        )
        val laserCtx = openOrFail(laserScene)
        try {
            var burstTick = -1L
            for (tick in 0L until 80L) {
                val frame = laserCtx.advance(Step(tick, 1.0, "sim-tick"))
                if (frame.projectileEvents.any { it.kind == "born" }) {
                    burstTick = tick
                    val victim = frame.units.single { it.unitId == "victim" }
                    assertEquals(0f, victim.shield!!.current)
                    assertEquals(950.0, victim.health, "350 damage minus 300 shield must spill 50 HP damage")
                    break
                }
            }
            assertTrue(burstTick >= 55L, "Laser burst must wait full ~60 tick warmup before firing, got $burstTick")
        } finally {
            laserCtx.close()
        }

        // 2) experimentalHoverTank continuous arc beam: same objectId rearmed, target-ended immediately on death, new id on 2nd target
        val fragileDummy = UnitDefinition(
            id = "fragileDummy",
            className = shieldedDummy.className,
            radius = shieldedDummy.radius,
            displayRadius = shieldedDummy.displayRadius,
            totalFrames = shieldedDummy.totalFrames,
            imagePath = shieldedDummy.imagePath,
            imageScale = shieldedDummy.imageScale,
            movement = shieldedDummy.movement,
            retainedUnconsumed = shieldedDummy.retainedUnconsumed,
            fogOfWarSightRange = shieldedDummy.fogOfWarSightRange,
            durability = DurabilityProfile(200.0, null),
        )
        val arcScene = CombatTestContent.scenario().copy(
            map = largePlainMap(60, 60),
            players = listOf(Player("p1", PlayerControl.LOCAL, "one"), Player("p2", PlayerControl.LOCAL, "two")),
            unitDefinitions = mapOf(arcTank.id to arcTank, fragileDummy.id to fragileDummy),
            units = listOf(
                UnitSpawn("arc", "p1", arcTank.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("t1", "p2", "fragileDummy", Position(300.0, 200.0), 270.0),
                UnitSpawn("t2", "p2", "fragileDummy", Position(340.0, 200.0), 270.0),
            ),
            combatContract = CombatContract(12, -1, mapOf("arc" to 1L, "t1" to 2L, "t2" to 3L), 10L),
        )
        val arcCtx = openOrFail(arcScene)
        try {
            assertIs<ActionResult.Accepted>(arcCtx.submit(MoveAction("walk-t1", "p2", "t1", Position(300.0, 250.0), arcCtx.world)))
            var firstBeamId = -1L
            var rearmedCount = 0
            var targetEndedObserved = false
            var secondBeamId = -1L
            for (tick in 0L until 60L) {
                val frame = arcCtx.advance(Step(tick, 1.0, "sim-tick"))
                for (ev in frame.projectileEvents) {
                    if (ev.kind == "born") {
                        if (firstBeamId < 0) firstBeamId = ev.projectile.objectId
                        else if (ev.projectile.targetUnitId == "t2") secondBeamId = ev.projectile.objectId
                    }
                    if (ev.kind == "rearmed" && ev.projectile.objectId == firstBeamId) rearmedCount++
                    if (ev.kind == "target-ended" && ev.projectile.objectId == firstBeamId) targetEndedObserved = true
                }
            }
            assertTrue(firstBeamId > 0L)
            assertTrue(rearmedCount >= 1, "Continuous arc beam must reuse single objectId across ticks (rearmedCount=$rearmedCount)")
            assertTrue(targetEndedObserved, "instantReuseLast beam must emit target-ended immediately upon target death")
            assertTrue(secondBeamId > firstBeamId, "Retargeting after first target died must create a fresh beam objectId")
        } finally {
            arcCtx.close()
        }

        // 3) Lightning multipliers: 2x shield vs 0.5x building
        val lightningScene = CombatTestContent.scenario().copy(
            map = largePlainMap(60, 60),
            unitDefinitions = mapOf(
                lightningTank.id to lightningTank,
                shieldedDummy.id to shieldedDummy,
                buildingDummy.id to buildingDummy,
            ),
            units = listOf(
                UnitSpawn("zapA", "p1", lightningTank.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("shieldEnemy", "p2", shieldedDummy.id, Position(280.0, 200.0), 270.0),
                UnitSpawn("zapB", "p1", lightningTank.id, Position(200.0, 420.0), 90.0),
                UnitSpawn("bldgEnemy", "p2", buildingDummy.id, Position(280.0, 420.0), 0.0),
            ),
            combatContract = CombatContract(13, -1, mapOf("zapA" to 1L, "shieldEnemy" to 2L, "zapB" to 3L, "bldgEnemy" to 4L), 10L),
        )
        val zapCtx = openOrFail(lightningScene)
        try {
            assertIs<ActionResult.Accepted>(zapCtx.submit(AttackAction("a1", "p1", "zapA", "shieldEnemy", zapCtx.world)))
            assertIs<ActionResult.Accepted>(zapCtx.submit(AttackAction("a2", "p1", "zapB", "bldgEnemy", zapCtx.world)))
            var frame = zapCtx.observe()
            for (tick in 0L until 70L) {
                frame = zapCtx.advance(Step(tick, 1.0, "sim-tick"))
                if (frame.units.single { it.unitId == "shieldEnemy" }.shield!!.current < 300f &&
                    (frame.units.single { it.unitId == "bldgEnemy" }.health ?: 1000.0) < 1000.0
                ) {
                    break
                }
            }
            val sEnemy = frame.units.single { it.unitId == "shieldEnemy" }
            val bEnemy = frame.units.single { it.unitId == "bldgEnemy" }
            assertEquals(100f, sEnemy.shield!!.current, "100 lightning * 2.0 shieldDamageMultiplier must consume 200 shield")
            assertEquals(950.0, bEnemy.health, "100 lightning * 0.5 buildingDamageMultiplier must deal 50 building damage")
        } finally {
            zapCtx.close()
        }
    }

    @Test
    fun `CoreUnitContentReader parses shield directional, energy pool, PD energyUsage, laserEffect, instantReuseLast, and multipliers end-to-end`() {
        val dir = Files.createTempDirectory("reforge-p019-003-reader-")
        try {
            val validPng = Files.readAllBytes(PointDefenseTestContent.native().imagePath)
            Files.write(dir.resolve("body.png"), validPng)
            Files.write(dir.resolve("beam.png"), validPng)
            Files.write(dir.resolve("shield.png"), validPng)
            Files.writeString(
                dir.resolve("arcUnit.json"),
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "p019ArcTank",
                    "displayText": "Arc Tank",
                    "maxHp": 900,
                    "mass": 3000,
                    "radius": 20,
                    "displayRadius": 22,
                    "energyMax": 12,
                    "energyRegen": 0.1,
                    "energyNeedsToRechargeToFull": true,
                    "buildSpeed": 0.002,
                    "price": 1500
                  },
                  "graphics": {
                    "image": "body.png",
                    "image_shield": "shield.png",
                    "total_frames": 1
                  },
                  "movement": {
                    "movementType": "HOVER",
                    "moveSpeed": 1.1,
                    "maxTurnSpeed": 3.5,
                    "moveAccelerationSpeed": 0.08,
                    "moveDecelerationSpeed": 0.08,
                    "turnAcceleration": 0.3
                  },
                  "attack": {
                    "canAttack": true,
                    "canAttackLandUnits": true,
                    "canAttackFlyingUnits": true,
                    "canAttackUnderwaterUnits": false,
                    "maxAttackRange": 250,
                    "shootDelay": 20,
                    "turretSize": 10,
                    "turretTurnSpeed": 6
                  },
                  "weapons": [
                    {
                      "name": "main",
                      "x": 0,
                      "y": 4,
                      "projectile": "arc",
                      "energyUsage": 1.5,
                      "warmup": 12
                    }
                  ],
                  "projectiles": [
                    {
                      "name": "arc",
                      "directDamage": 80,
                      "life": 21,
                      "speed": 12,
                      "instant": true,
                      "laserEffect": true,
                      "instantReuseLast": true,
                      "lightingEffect": true,
                      "shieldDamageMultiplier": 1.75,
                      "shieldDeflectionMultiplier": 0.4,
                      "buildingDamageMultiplier": 0.6,
                      "beamImage": "beam.png",
                      "beamStartImage": "beam.png",
                      "beamEndImage": "beam.png"
                    }
                  ],
                  "abilities": [
                    {
                      "name": "shield",
                      "type": "shield",
                      "maximum": 250,
                      "regeneration": 0.25,
                      "directional": true
                    },
                    {
                      "name": "pd",
                      "type": "pointDefense",
                      "range": 140,
                      "muzzleOffsetX": 0,
                      "muzzleOffsetY": 2,
                      "recharge": 0.1,
                      "cost": 0.5,
                      "energyUsage": 0.8,
                      "initialEnergy": 1.0
                    }
                  ]
                }
                """.trimIndent(),
            )
            Files.writeString(
                dir.resolve("pack.json"),
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "test:p019-003-reader",
                  "name": "P019-003 Reader Test",
                  "units": [
                    { "type": "unit", "file": "arcUnit.json" }
                  ]
                }
                """.trimIndent(),
            )
            val loaded = ContentLoader.loadContentPack(dir)
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(loaded, "Pack failed to load: $loaded").value
            val def = pack.units.getValue("p019ArcTank")
            assertEquals(ShieldProfile(250f, 0.25f, directional = true), def.shield)
            assertEquals(EnergyProfile(12f, 0.1f, 0.1f, needsFullRecharge = true), def.energy)
            assertEquals(0.8f, assertNotNull(def.pointDefense).energyUsage)
            val combat = assertNotNull(def.combat)
            assertEquals(1.5f, combat.energyUsage)
            assertTrue(combat.projectile.laserEffect)
            assertTrue(combat.projectile.instantReuseLast)
            assertTrue(combat.projectile.lightning)
            assertEquals(1.75, combat.projectile.damageModifiers.shieldDamage)
            assertEquals(0.4, combat.projectile.damageModifiers.shieldDeflection)
            assertEquals(0.6, combat.projectile.damageModifiers.building)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun UnitDefinition.copyId(
        newId: String,
        combat: CombatProfile? = this.combat,
        shield: ShieldProfile? = this.shield,
        shieldImagePath: Path? = this.shieldImagePath,
    ): UnitDefinition = UnitDefinition(
        id = newId,
        className = className,
        radius = radius,
        displayRadius = displayRadius,
        totalFrames = totalFrames,
        imagePath = imagePath,
        imageScale = imageScale,
        movement = movement,
        retainedUnconsumed = retainedUnconsumed,
        fogOfWarSightRange = fogOfWarSightRange,
        combat = combat,
        durability = durability,
        building = building,
        production = production,
        build = build,
        directHitTargetKind = directHitTargetKind,
        pointDefense = pointDefense,
        upgrades = upgrades,
        income = income,
        builder = builder,
        construction = construction,
        deathExplosion = deathExplosion,
        mech = mech,
        rotor = rotor,
        fixedUnderwaterTarget = fixedUnderwaterTarget,
        authoredWaterCombat = authoredWaterCombat,
        shadowImagePath = shadowImagePath,
        shield = shield,
        shieldImagePath = shieldImagePath,
        submarine = submarine,
        amphibiousJet = amphibiousJet,
        transport = transport,
        transportSlots = transportSlots,
        transportSettings = transportSettings,
        energy = energy,
        customActions = customActions,
        afterburnTrailImagePath = afterburnTrailImagePath,
        groundHeight = groundHeight,
        maintenance = maintenance,
        reclaimPrice = reclaimPrice,
        selfRegenRate = selfRegenRate,
        techLevel = techLevel,
        nuclearSilo = nuclearSilo,
        attachmentLayout = attachmentLayout,
        attachmentModule = attachmentModule,
        afterburn = afterburn,
        blink = blink,
        attackMovement = attackMovement,
        initialWeaponFlagZero = initialWeaponFlagZero,
        authoredAirCombat = authoredAirCombat,
        authoredMaintenance = authoredMaintenance,
        movementCollision = movementCollision,
        mass = mass,
        explicitMovementCollision = explicitMovementCollision,
        overrideAndReplace = overrideAndReplace,
        aiHints = aiHints,
        deathSound = deathSound,
        displayText = displayText,
        displayTextZh = displayTextZh,
        displayDescription = displayDescription,
        displayDescriptionZh = displayDescriptionZh,
        isBio = isBio,
    )

    private fun UnitDefinition.copyCombat(newCombat: CombatProfile?): UnitDefinition = copyId(id, combat = newCombat)
}
