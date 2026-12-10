package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

class EngP019002OpenRulesAndSoundTest {
    private fun simSourceDir(): Path {
        val candidateRoots = listOf(Path.of(""), Path.of(".."), Path.of("../.."))
        return candidateRoots
            .map { it.toAbsolutePath().normalize().resolve("Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim") }
            .first { Files.isDirectory(it) }
    }

    @Test
    fun `runtime admission maintenance upgrade transport factory and combat modules have zero representative unit ID locks`() {
        val simDir = simSourceDir()
        val forbiddenUnitIdLiterals = listOf(
            "\"builder\"", "\"c_tank\"", "\"c_turret_t1\"", "\"c_turret_t1_artillery\"", "\"c_turret_t2_gun\"",
            "\"laserDefence\"", "\"seaFactory\"", "\"seaFactoryT2\"", "\"airFactory\"", "\"airFactoryT2\"",
            "\"mechFactory\"", "\"mechFactoryT2\"", "\"experimentalLandFactory\"",
            "\"nautilusSubmarine\"", "\"nautilusSubmarineSurface\"", "\"nautilusSubmarineLand\"",
            "\"hovercraft\"", "\"dropship\"", "\"aaBeamGunship\"", "\"mechGun\"", "\"mechFlame\"",
            "\"heavyBattleship\"", "\"robotCrab\"", "\"robotCrabWater\"",
            "\"extractorT1\"", "\"extractorT2\"", "\"extractorT3\"",
            "\"fabricatorT1\"", "\"fabricatorT2\"", "\"fabricatorT3\"",
            "\"repairbay\"", "\"commandCenter\"", "\"experimentalTank\"",
            "ModularSpiderRules.LIGHTNING", "ModularSpiderRules.LASER_DEFENSE",
            "BomberRules.ID", "MechFlameRules.ID", "ScoutBotRules.ids",
            "OrdinaryUpgradeContent.turret", "OrdinaryUpgradeContent.economic",
            "OrdinaryUpgradeContent.baseTypeId", "OrdinaryUpgradeContent.constructionBaseTypeId",
        )
        val guardedFiles = listOf(
            "economy/MaintenanceRules.kt",
            "economy/UpgradeRules.kt",
            "economy/OrdinaryUpgrades.kt",
            "economy/BuildingWork.kt",
            "units/Transport.kt",
            "tactics/FactoryExit.kt",
            "combat/CombatTargetQuery.kt",
            "runtime/CandidateStep.kt",
            "runtime/ScenarioValidation.kt",
            "combat/CombatSimulation.kt",
        )
        for (fileName in guardedFiles) {
            val source = Files.readString(simDir.resolve(fileName))
            for (token in forbiddenUnitIdLiterals) {
                assertFalse(
                    token in source,
                    "$fileName must not contain hardcoded unit identity or closed dictionary token: $token",
                )
            }
        }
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

    private fun plainMap(widthTiles: Int = 40, heightTiles: Int = 40): MapDefinition = MapDefinition(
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
        waterCellsOverride = BooleanArray(widthTiles * heightTiles) { idx -> (idx % widthTiles) >= widthTiles / 2 },
        nativeLiquidCellsOverride = BooleanArray(widthTiles * heightTiles) { idx -> (idx % widthTiles) >= widthTiles / 2 },
    )

    @Test
    fun `custom non-standard ID defense tower factory upgrade multi-slot transport and non-builder engineer run cleanly`() {
        val asset = testAsset()
        val towerT2 = UnitDefinition(
            id = "obsidianPrismTowerT2",
            className = "CustomUnitMetadata",
            radius = 22.0,
            displayRadius = 24.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 18,
            combat = CombatProfile(
                maxHp = 1800.0,
                attackRange = 260.0,
                shootDelay = 30.0,
                turretSize = 10.0,
                turretTurnSpeed = 4.0,
                turretTurnAcceleration = 0.2,
                projectile = ProjectileProfile(
                    directDamage = 85.0,
                    life = 60.0,
                    speed = 10.0,
                    appearance = ProjectileVisualDescriptor("prism", color = "#33ccff", drawSize = 3.5f, largeHitEffect = true),
                    hitSound = WorldSoundEvents.resolve("missile-hit"),
                ),
                turretImagePath = null,
                deadImagePath = null,
                turretImageScale = 1.0,
                fireSound = WorldSoundEvents.resolve("plasma-fire"),
            ),
            durability = DurabilityProfile(1800.0, asset),
            building = BuildingProfile(BuildingFootprint(0, 0, 1, 1), anchor = FootprintAnchor(20f, 20f)),
            construction = ConstructionProfile(2200L, 0.001f),
            techLevel = 2,
            pointDefense = PointDefenseProfile(range = 140.0, fireSound = WorldSoundEvents.resolve("point-defense-intercept")),
        )
        val towerT1 = UnitDefinition(
            id = "obsidianPrismTower",
            className = "CustomUnitMetadata",
            radius = 22.0,
            displayRadius = 24.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 16,
            combat = towerT2.combat!!.copy(maxHp = 900.0),
            durability = DurabilityProfile(900.0, asset),
            building = towerT2.building,
            construction = ConstructionProfile(800L, 0.002f),
            upgrades = UpgradeProfile(listOf(UpgradeActionProfile("up_prism_t2", "obsidianPrismTowerT2", 1400L, 0.05f))),
            techLevel = 1,
        )
        val hydroCorvette = UnitDefinition(
            id = "hydroCorvette",
            className = "CustomUnitMetadata",
            radius = 16.0,
            displayRadius = 18.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.WATER, 1.4, 0.05, 0.05, 2.0, 0.2, false, false),
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(380.0, asset),
            build = BuildProfile(650L, 0.05f),
            transportSlots = 3,
        )
        val lightSkiff = hydroCorvette.copyId("lightSkiff", BuildProfile(300L, 0.05f), slots = 2)
        val navalYardT2 = UnitDefinition(
            id = "navalYardOmega",
            className = "CustomUnitMetadata",
            radius = 40.0,
            displayRadius = 40.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 16,
            durability = DurabilityProfile(1400.0, asset),
            building = BuildingProfile(BuildingFootprint(-1, -1, 1, 2), placementFootprint = BuildingFootprint(-2, -1, 2, 4)),
            production = ProductionProfile(listOf("hydroCorvette", "lightSkiff"), FactoryExitProfile.NATIVE_SEA),
            build = BuildProfile(2800L, 0.0007f),
            construction = ConstructionProfile(2800L, 0.0007f),
            techLevel = 2,
        )
        val navalYardT1 = UnitDefinition(
            id = "navalYardAlpha",
            className = "CustomUnitMetadata",
            radius = 40.0,
            displayRadius = 40.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 16,
            durability = DurabilityProfile(1000.0, asset),
            building = navalYardT2.building,
            production = ProductionProfile(listOf("lightSkiff"), FactoryExitProfile.NATIVE_SEA),
            build = BuildProfile(1100L, 0.001f),
            construction = ConstructionProfile(1100L, 0.001f),
            upgrades = UpgradeProfile(listOf(UpgradeActionProfile("upgrade_omega", "navalYardOmega", 1700L, 0.1f))),
            techLevel = 1,
        )
        val amphCarrier = UnitDefinition(
            id = "amphCarrier",
            className = "CustomUnitMetadata",
            radius = 18.0,
            displayRadius = 18.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.HOVER, 1.1, 0.04, 0.05, 2.0, 0.2, false, false, hover = HoverProfile()),
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(500.0, asset),
            transport = TransportProfile.AUTHORED,
            transportSettings = TransportSettings(capacity = 4, passengerMovement = MovementType.WATER, unloadTerrain = TransportUnloadTerrain.LIQUID, unloadTicks = 10),
        )
        val amphConstructor = UnitDefinition(
            id = "amphibConstructor",
            className = "CustomUnitMetadata",
            radius = 12.0,
            displayRadius = 12.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.HOVER, 0.75, 0.04, 0.05, 2.0, 0.2, false, false, hover = HoverProfile()),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 16,
            durability = DurabilityProfile(250.0, asset),
            builder = BuilderProfile(listOf("obsidianPrismTower", "navalYardAlpha")),
            build = BuildProfile(450L, 0.003f),
        )
        val definitions = listOf(towerT1, towerT2, hydroCorvette, lightSkiff, navalYardT1, navalYardT2, amphCarrier, amphConstructor)
            .associateBy { it.id }
        val map = plainMap()
        val required = MaintenanceContract.requiredBuildingTypeIds(definitions)
        val prices = required.associateWith { id -> definitions.getValue(id).construction!!.price }
        val scenario = Scenario(
            scenarioId = "eng-p019-002-open",
            map = map,
            unitDefinitions = definitions,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
            units = listOf(
                UnitSpawn("eng", "p1", "amphibConstructor", Position(110.0, 110.0), 0.0),
                UnitSpawn("tower", "p1", "obsidianPrismTower", Position(170.0, 110.0), 0.0),
                UnitSpawn("yard", "p1", "navalYardAlpha", Position(560.0, 200.0), 0.0),
                UnitSpawn("carrier", "p1", "amphCarrier", Position(520.0, 320.0), 0.0),
                UnitSpawn("heavy", "p1", "hydroCorvette", Position(525.0, 320.0), 0.0),
                UnitSpawn("skiff", "p1", "lightSkiff", Position(530.0, 340.0), 0.0),
            ),
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(101, -1, mapOf("eng" to 1L, "tower" to 2L, "yard" to 3L, "carrier" to 4L, "heavy" to 5L, "skiff" to 6L), 10L),
            economyContract = EconomyContract(mapOf("p1" to 20000L, "p2" to 0L)),
            maintenanceContract = MaintenanceContract(prices),
        )
        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted, "Expected open scenario admission, got $init")
        val context = init.context
        try {
            // 1. Custom non-"builder" builds custom ID tower
            val buildRes = context.submit(BuildAction("b1", "p1", "eng", "obsidianPrismTower", Position(250.0, 110.0), "a".repeat(32), context.world))
            assertTrue(buildRes is ActionResult.Accepted, "Build failed: $buildRes")
            // 2. Custom tower upgrades to T2 via open UpgradeRules
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("u1", "p1", "tower", "up_prism_t2", context.world)))
            // 3. Custom factory upgrades from T1 to T2
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("u2", "p1", "yard", "upgrade_omega", context.world)))
            // 4. Multi-slot passenger load: heavy (3/4 slots) fits; skiff (+2 = 5/4) is rejected with transport-full
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("l1", "p1", "heavy", "carrier", LoadDirection.INTO, context.world)))
            var step = 0L
            repeat(40) { context.advance(Step(step++, 1.0, "sim-tick")) }
            assertEquals("obsidianPrismTowerT2", context.observe().units.single { it.unitId == "tower" }.typeId)
            assertEquals("navalYardOmega", context.observe().units.single { it.unitId == "yard" }.typeId)
            assertEquals(3, context.observe().units.single { it.unitId == "carrier" }.transport!!.occupiedSlots)
            val overload = assertIs<ActionResult.Rejected>(context.submit(LoadAction("l2", "p1", "skiff", "carrier", LoadDirection.INTO, context.world)))
            assertEquals("transport-full", overload.error.code)
            assertEquals(3, context.observe().units.single { it.unitId == "carrier" }.transport!!.occupiedSlots)
            // 5. Reclaim works cleanly from non-"builder" unit
            assertIs<ActionResult.Accepted>(context.submit(ReclaimUnitAction("r1", "p1", "eng", "tower", context.world)))
        } finally {
            context.close()
        }
    }

    @Test
    fun `all 21 open world sound events and custom projectile appearances emit and pass SoundAuthority spatial filtering`() {
        val asset = testAsset()
        val specs = WorldSoundEvents.ALL
        assertEquals(21, specs.size)

        val authority = SoundAuthority()
        val world = WorldHandle("sound-world")
        val nearListener = SoundListener(Position(200.0, 200.0), halfWidth = 250f, zoom = 1f)
        val farListener = SoundListener(Position(5000.0, 5000.0), halfWidth = 250f, zoom = 1f)

        // Exercise every single #1..#21 WorldSoundEvents entry through CombatSimulation triggers & SoundAuthority
        val batchTriggers = specs.map { spec ->
            SoundTriggerObservation(spec.eventId, Position(220.0, 210.0), maxOf(0.2f, spec.defaultVolume), spec.defaultPitchRange.max)
        }
        val map = plainMap()
        val shooter = UnitDefinition(
            id = "customSoundTester",
            className = "CustomUnitMetadata",
            radius = 16.0,
            displayRadius = 18.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.LAND, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            combat = CombatProfile(
                maxHp = 500.0,
                attackRange = 220.0,
                shootDelay = 5.0,
                turretSize = 8.0,
                turretTurnSpeed = 10.0,
                turretTurnAcceleration = 0.0,
                projectile = ProjectileProfile(
                    directDamage = 60.0,
                    life = 60.0,
                    speed = 25.0,
                    hitSound = WorldSoundEvents.resolve("missile-hit", volumeOverride = 0.5f),
                    appearance = ProjectileVisualDescriptor("custom-red", color = "#ff4422", drawSize = 4.2f, drawType = 2, frame = 1, largeHitEffect = true),
                ),
                turretImagePath = null,
                deadImagePath = null,
                turretImageScale = 1.0,
                fireSound = WorldSoundEvents.resolve("heavy-autocannon-fire", volumeOverride = 0.4f),
            ),
            durability = DurabilityProfile(500.0, asset),
            deathSound = WorldSoundEvents.resolve("bug-die", volumeOverride = 0.8f),
        )
        val targetDef = shooter.copyId("customSoundTarget", null, 1).let {
            UnitDefinition(
                id = "customSoundTarget",
                className = "CustomUnitMetadata",
                radius = 16.0,
                displayRadius = 18.0,
                totalFrames = 1,
                imagePath = asset,
                imageScale = 1.0,
                movement = MovementProfile(MovementType.LAND, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(40.0, asset),
                deathSound = WorldSoundEvents.resolve("bug-die", volumeOverride = 0.8f),
                isBio = true,
            )
        }
        val scenario = Scenario(
            scenarioId = "eng-p019-002-sounds",
            map = map,
            unitDefinitions = mapOf(shooter.id to shooter, targetDef.id to targetDef),
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
            units = listOf(
                UnitSpawn("s1", "p1", shooter.id, Position(200.0, 200.0), 0.0),
                UnitSpawn("t1", "p2", targetDef.id, Position(260.0, 200.0), 180.0),
            ),
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(99, -1, mapOf("s1" to 1L, "t1" to 2L), 10L),
        )
        val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val emitted = mutableListOf<SoundTriggerObservation>()
            var sawCustomAppearance = false
            for (step in 0L..25L) {
                val obs = context.advance(Step(step, 1.0, "sim-tick"))
                emitted += obs.soundTriggers
                if (obs.projectiles.any { it.appearance.name == "CUSTOM:custom-red" && it.appearance.red == 255 && it.appearance.green == 68 && it.appearance.blue == 34 && it.appearance.drawSize == 4.2f }) {
                    sawCustomAppearance = true
                }
            }
            assertTrue(sawCustomAppearance, "Expected open ProjectileAppearance.fromDescriptor output")
            val eventIds = emitted.map { it.eventId }.toSet()
            assertTrue("reforge:events/heavy-autocannon-fire" in eventIds)
            assertTrue("reforge:events/missile-hit" in eventIds)
            assertTrue("reforge:events/bug-die" in eventIds)

            // Verify SoundAuthority passes all #1..#21 within distance and strips distant triggers
            val nearObs = Observation(
                sampleId = "s-sound",
                worldId = "sound-world",
                scenarioId = "eng-p019-002-sounds",
                stepIndex = 999L,
                simulationTime = 999.0,
                units = emptyList(),
                events = emptyList(),
                actionResults = emptyList(),
                soundTriggers = batchTriggers,
            )
            val nearBatch = authority.consume(world, "p1", nearObs, nearListener)
            assertEquals(21, nearBatch.sounds.size)
            assertEquals(specs.map { it.eventId }.toSet(), nearBatch.sounds.map { it.eventId }.toSet())
            val farBatch = SoundAuthority().consume(world, "p1", nearObs, farListener)
            assertTrue(farBatch.sounds.isEmpty())
        } finally {
            context.close()
        }
    }

    @Test
    fun `open multi-branch and 2-tier economic buildings and lower-HP T2 factory upgrade succeed`() {
        val asset = testAsset()
        val seaCorvette = UnitDefinition(
            id = "openCorvette",
            className = "CustomUnitMetadata",
            radius = 16.0,
            displayRadius = 18.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.WATER, 1.3, 0.05, 0.05, 2.0, 0.2, false, false),
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(300.0, asset),
            build = BuildProfile(400L, 0.05f),
        )
        val lowHpT2Factory = UnitDefinition(
            id = "trimSeaYardT2",
            className = "CustomUnitMetadata",
            radius = 40.0,
            displayRadius = 40.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 16,
            durability = DurabilityProfile(1000.0, asset),
            building = BuildingProfile(BuildingFootprint(-1, -1, 1, 2), placementFootprint = BuildingFootprint(-2, -1, 2, 4)),
            production = ProductionProfile(listOf("openCorvette"), FactoryExitProfile.NATIVE_SEA),
            build = BuildProfile(2000L, 0.001f),
            construction = ConstructionProfile(2000L, 0.001f),
            techLevel = 2,
        )
        val highHpT1Factory = UnitDefinition(
            id = "heavySeaYardT1",
            className = "CustomUnitMetadata",
            radius = 40.0,
            displayRadius = 40.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 16,
            durability = DurabilityProfile(1200.0, asset),
            building = lowHpT2Factory.building,
            production = ProductionProfile(listOf("openCorvette"), FactoryExitProfile.NATIVE_SEA),
            build = BuildProfile(1000L, 0.001f),
            construction = ConstructionProfile(1000L, 0.001f),
            upgrades = UpgradeProfile(listOf(UpgradeActionProfile("upgrade_trim", "trimSeaYardT2", 1000L, 0.5f))),
            techLevel = 1,
        )
        val econBranchB = UnitDefinition(
            id = "customRefineryBeta",
            className = "CustomUnitMetadata",
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(1500.0, asset),
            building = BuildingProfile(BuildingFootprint(-1, -1, 1, 1), anchor = FootprintAnchor(10f, 10f)),
            construction = ConstructionProfile(3500L, 0.001f),
            income = IncomeProfile(40f, 18f),
            techLevel = 2,
        )
        val econBranchA = econBranchB.copyId("customRefineryAlpha", slots = 1)
        val econBase = UnitDefinition(
            id = "customRefineryT1",
            className = "CustomUnitMetadata",
            radius = 20.0,
            displayRadius = 20.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(700.0, asset),
            building = econBranchB.building,
            construction = ConstructionProfile(1500L, 0.001f),
            income = IncomeProfile(40f, 5f),
            upgrades = UpgradeProfile(
                listOf(
                    UpgradeActionProfile("branch_alpha", "customRefineryAlpha", 2000L, 0.5f),
                    UpgradeActionProfile("branch_beta", "customRefineryBeta", 2000L, 0.5f),
                )
            ),
            techLevel = 1,
        )
        val worker = UnitDefinition(
            id = "customMason",
            className = "CustomUnitMetadata",
            radius = 10.0,
            displayRadius = 10.0,
            totalFrames = 1,
            imagePath = asset,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.LAND, 0.7, 0.05, 0.05, 2.0, 0.2, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            durability = DurabilityProfile(200.0, asset),
            builder = BuilderProfile(listOf("customRefineryT1", "heavySeaYardT1")),
            build = BuildProfile(400L, 0.002f),
        )
        val defs = listOf(seaCorvette, lowHpT2Factory, highHpT1Factory, econBranchA, econBranchB, econBase, worker)
            .associateBy { it.id }
        val map = plainMap()
        val prices = MaintenanceContract.requiredBuildingTypeIds(defs).associateWith { defs.getValue(it).construction!!.price }
        val scenario = Scenario(
            scenarioId = "eng-p019-002-open-econ-and-factory-hp",
            map = map,
            unitDefinitions = defs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
            units = listOf(
                UnitSpawn("yard", "p1", "heavySeaYardT1", Position(560.0, 200.0), 0.0),
                UnitSpawn("econ", "p1", "customRefineryT1", Position(130.0, 130.0), 0.0),
                UnitSpawn("mason", "p1", "customMason", Position(80.0, 80.0), 0.0),
            ),
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(101, -1, mapOf("yard" to 1L, "econ" to 2L, "mason" to 3L), 10L),
            economyContract = EconomyContract(mapOf("p1" to 20000L, "p2" to 0L)),
            maintenanceContract = MaintenanceContract(prices),
        )
        val init = SimulationContext.initialize(scenario)
        assertTrue(init is InitResult.Accepted, "Expected multi-branch 2-tier econ + lower-HP T2 factory acceptance, got $init")
        val context = init.context
        try {
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("u-yard", "p1", "yard", "upgrade_trim", context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("u-econ", "p1", "econ", "branch_beta", context.world)))
            for (step in 0L..5L) {
                context.advance(Step(step, 1.0, "sim-tick"))
            }
            val obs = context.observe()
            val yard = obs.units.single { it.unitId == "yard" }
            val econ = obs.units.single { it.unitId == "econ" }
            assertEquals("trimSeaYardT2", yard.typeId)
            assertEquals(1000.0, yard.health!!, 1e-6)
            assertEquals("customRefineryBeta", econ.typeId)
        } finally {
            context.close()
        }
    }

    @Test
    fun `CoreUnitContentReader loads custom world sounds point defense fireSound and custom projectile appearance`() {
        val dir = Files.createTempDirectory("eng-p019-002-reader-")
        try {
            val img = java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            val bodyPng = dir.resolve("body.png")
            javax.imageio.ImageIO.write(img, "png", bodyPng.toFile())
            val unitFile = dir.resolve("customLaserSentry.json")
            Files.writeString(
                unitFile,
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "customLaserSentry",
                    "class": "CustomUnitMetadata",
                    "maxHp": 600,
                    "mass": 1500,
                    "radius": 18,
                    "price": 900,
                    "buildSpeed": 0.002,
                    "death_sound_event": "unit-explode",
                    "death_sound_vol": 0.85
                  },
                  "graphics": {
                    "image": "body.png",
                    "total_frames": 1
                  },
                  "movement": {
                    "movementType": "HOVER",
                    "moveSpeed": 0.9,
                    "maxTurnSpeed": 3.0,
                    "moveAccelerationSpeed": 0.05,
                    "moveDecelerationSpeed": 0.05,
                    "turnAcceleration": 0.2
                  },
                  "attack": {
                    "canAttack": true,
                    "canAttackLandUnits": true,
                    "canAttackFlyingUnits": true,
                    "canAttackUnderwaterUnits": false,
                    "maxAttackRange": 220,
                    "shootDelay": 25,
                    "turretSize": 12,
                    "turretTurnSpeed": 5
                  },
                  "weapons": [
                    {
                      "name": "main",
                      "x": 0,
                      "y": 4,
                      "projectile": "orb",
                      "shoot_sound_event": "plasma-fire",
                      "shoot_sound_vol": 0.7
                    }
                  ],
                  "projectiles": [
                    {
                      "name": "orb",
                      "directDamage": 45,
                      "life": 50,
                      "speed": 8,
                      "color": "#44ddaa",
                      "drawSize": 4.5,
                      "largeHitEffect": true,
                      "hit_sound_event": "missile-hit",
                      "hit_sound_vol": 0.6
                    }
                  ],
                  "abilities": [
                    {
                      "name": "pd",
                      "type": "pointDefense",
                      "range": 140,
                      "muzzleOffsetX": 0,
                      "muzzleOffsetY": 2,
                      "recharge": 0.01,
                      "cost": 0.25,
                      "initialEnergy": 1.0,
                      "shoot_sound_event": "point-defense-intercept",
                      "shoot_sound_vol": 0.9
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
                  "id": "test:open-sound-pd",
                  "name": "Open Sound PD Test",
                  "units": [
                    { "type": "unit", "file": "customLaserSentry.json" }
                  ]
                }
                """.trimIndent(),
            )
            val packRes = ContentLoader.loadContentPack(dir)
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(packRes, "Load failed: $packRes").value
            val def = pack.units.getValue("customLaserSentry")
            assertEquals("reforge:events/unit-explode", def.deathSound?.eventId)
            assertEquals("reforge:events/plasma-fire", def.combat?.fireSound?.eventId)
            assertEquals("reforge:events/missile-hit", def.combat?.projectile?.hitSound?.eventId)
            assertEquals("reforge:events/point-defense-intercept", def.pointDefense?.fireSound?.eventId)
            val appearance = ProjectileAppearance.fromDescriptor(def.combat?.projectile?.appearance)
            assertEquals(4.5f, appearance.drawSize)
            assertTrue(appearance.largeHitEffect)
            assertEquals(0x44, appearance.red)
            assertEquals(0xdd, appearance.green)
            assertEquals(0xaa, appearance.blue)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun UnitDefinition.copyId(newId: String, newBuild: BuildProfile? = build, slots: Int = transportSlots): UnitDefinition =
        UnitDefinition(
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
            build = newBuild,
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
            transportSlots = slots,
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
}
