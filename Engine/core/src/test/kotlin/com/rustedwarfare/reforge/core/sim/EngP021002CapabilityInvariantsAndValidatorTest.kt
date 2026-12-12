package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.economy.*

/**
 * ENG-P021-002 end-to-end verification:
 * 1. Custom unit IDs and custom numeric stats reuse native capabilities (repair bay,
 *    attachment chassis/modules, submersible carrier + amphibious product + ground-launch
 *    payload, heavy experimental factory, and building upgrades) without forging original
 *    representative unit IDs.
 * 2. ADR-017 exclusion of `experimentalGunship` / `experimentalGunshipLanded` stays enforced.
 * 3. Bad references, cyclic `linkDelayWithTurret`, zero-refund upgrade cycles, and
 *    negative-net-cost arbitrage cycles are rejected both at pack composition and direct
 *    unsealed scenario admission.
 * 4. Sealed [LoadedContentSet] hits the O(1) cross-unit graph skip fast-path, cannot be
 *    mutated in place, and any derived copy automatically falls back to full validation.
 */
class EngP021002CapabilityInvariantsAndValidatorTest {

    private fun writePng(path: Path, width: Int = 24, height: Int = 24) {
        Files.createDirectories(path.parent)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        ImageIO.write(image, "png", path.toFile())
    }

    private fun withTempPack(
        packId: String,
        units: Map<String, String>,
        block: (Path) -> Unit,
    ) {
        val dir = Files.createTempDirectory("eng-p021-002-")
        try {
            writePng(dir.resolve("units/base.png"))
            writePng(dir.resolve("units/dead.png"))
            writePng(dir.resolve("units/turret.png"), 16, 16)
            writePng(dir.resolve("units/slot.png"), 16, 16)
            val unitEntries = units.keys.joinToString(",\n") { id ->
                """    { "type": "unit", "file": "units/$id.json" }"""
            }
            Files.writeString(
                dir.resolve("pack.json"),
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "$packId",
                  "name": "$packId",
                  "units": [
                $unitEntries
                  ]
                }
                """.trimIndent(),
            )
            for ((id, body) in units) {
                val unitPath = dir.resolve("units/$id.json")
                Files.createDirectories(unitPath.parent)
                Files.writeString(unitPath, body)
            }
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun openMap(water: Boolean = false): MapDefinition {
        val w = 24
        val h = 24
        val land = BooleanArray(w * h) { water }
        val waterMask = BooleanArray(w * h) { !water }
        val hover = BooleanArray(w * h) { false }
        val gids = IntArray(w * h) { 1 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = gids,
            blocking = BlockingGrid(w, h, land),
            waterBlockingOverride = BlockingGrid(w, h, waterMask),
            hoverBlockingOverride = BlockingGrid(w, h, hover),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, hover),
        )
    }

    private fun baseScenario(
        map: MapDefinition,
        units: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        p1Balance: Long = 50_000L,
    ): Scenario = Scenario(
        scenarioId = "eng-p021-002-e2e",
        map = map,
        unitDefinitions = units,
        players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
        units = spawns,
        coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
        timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
        movementContract = MovementContract(16.0, 4.0),
        combatContract = CombatContract(
            worldSeed = 2026002,
            initialFrameCounter = -1,
            unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
            nextObjectId = spawns.size + 20L,
        ),
        economyContract = EconomyContract(mapOf("p1" to p1Balance, "p2" to 0L)),
    )

    @Test
    fun custom_mod_repair_dock_attachment_carrier_heavy_factory_and_upgrade_work_end_to_end() {
        val modUnits = linkedMapOf(
            "modRepairDock" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "modRepairDock",
                    "class": "CustomUnitMetadata",
                    "isBuilding": true,
                    "radius": 24,
                    "displayRadius": 24,
                    "footprint": "-1,-1,1,1",
                    "constructionFootprint": "-1,-1,1,1",
                    "mass": 10000,
                    "techLevel": 1,
                    "maxHp": 1650,
                    "price": 2250,
                    "buildSpeed": 0.0012,
                    "fogOfWarSightRange": 18
                  },
                  "abilities": [
                    { "name": "repairBay", "type": "repairBay" }
                  ],
                  "graphics": { "total_frames": 1, "image": "base.png", "image_wreak": "dead.png" },
                  "movement": { "movementType": "NONE", "moveSpeed": 0, "maxTurnSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "turnAcceleration": 0 }
                }
            """.trimIndent(),
            "modScoutTank" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "modScoutTank",
                    "class": "CustomUnitMetadata",
                    "price": 450,
                    "maxHp": 600,
                    "mass": 3000,
                    "radius": 14,
                    "displayRadius": 14,
                    "buildSpeed": 0.05,
                    "fogOfWarSightRange": 16
                  },
                  "graphics": { "total_frames": 1, "image": "base.png", "image_turret": "turret.png" },
                  "attack": { "canAttack": true, "canAttackFlyingUnits": false, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "maxAttackRange": 150, "shootDelay": 45, "turretSize": 10, "turretTurnSpeed": 4 },
                  "weapons": [
                    { "name": "1", "x": 0, "y": 0, "projectile": "1" }
                  ],
                  "projectiles": [
                    { "name": "1", "directDamage": 25, "life": 60, "speed": 5 }
                  ],
                  "movement": { "movementType": "LAND", "moveSpeed": 1.1, "moveAccelerationSpeed": 0.07, "moveDecelerationSpeed": 0.17, "maxTurnSpeed": 3.5, "turnAcceleration": 0.25 }
                }
            """.trimIndent(),
            "modEmptySlot" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "mass": 90000,
                    "name": "modEmptySlot",
                    "class": "CustomUnitMetadata",
                    "price": 500,
                    "maxHp": 1200,
                    "radius": 12,
                    "selfRegenRate": 1200,
                    "isUnselectable": true,
                    "canNotBeDirectlyAttacked": true,
                    "fogOfWarSightRange": 6
                  },
                  "graphics": { "image": "slot.png", "total_frames": 1 },
                  "actions": [
                    { "name": "mountModGun", "convertTo": "modGunModule", "price": 800, "buildSpeed": 0, "setBuilt": 0 }
                  ]
                }
            """.trimIndent(),
            "modGunModule" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "mass": 10000,
                    "name": "modGunModule",
                    "class": "CustomUnitMetadata",
                    "price": 800,
                    "maxHp": 1400,
                    "radius": 12,
                    "displayRadius": 12,
                    "isUnselectable": true,
                    "canNotBeDirectlyAttacked": false,
                    "selfBuildRate": 0.05,
                    "selfRegenRate": 0.2,
                    "fogOfWarSightRange": 8
                  },
                  "graphics": { "image": "slot.png", "image_turret": "turret.png", "total_frames": 1 },
                  "attack": { "canAttackFlyingUnits": false, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "maxAttackRange": 190, "turretSize": 12, "turretTurnSpeed": 3, "shootDelay": 35 },
                  "weapons": [
                    { "name": "1", "x": 0, "y": 0, "projectile": "1" }
                  ],
                  "projectiles": [
                    { "name": "1", "directDamage": 40, "speed": 6, "life": 80 }
                  ],
                  "actions": [
                    { "name": "cancel", "convertTo": "modEmptySlot", "refundCredits": 800, "addAllActionCooldownsTime": 60 },
                    { "name": "reclaim", "convertTo": "modEmptySlot", "buildSpeed": 90, "refundCredits": 400 }
                  ]
                }
            """.trimIndent(),
            "modCarrierChassis" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "abilities": [
                    { "name": "shield", "type": "shield", "maximum": 1800, "regeneration": 0.25 }
                  ],
                  "core": {
                    "mass": 50000,
                    "name": "modCarrierChassis",
                    "class": "CustomUnitMetadata",
                    "price": 18000,
                    "buildSpeed": 0.0005,
                    "maxHp": 6500,
                    "radius": 34,
                    "fogOfWarSightRange": 20
                  },
                  "graphics": {
                    "image": "base.png",
                    "image_wreak": "dead.png",
                    "image_slotUi": "slot.png",
                    "total_frames": 1
                  },
                  "movement": {
                    "movementType": "OVER_CLIFF_WATER",
                    "moveSpeed": 0.7,
                    "moveAccelerationSpeed": 0.02,
                    "moveDecelerationSpeed": 0.02,
                    "maxTurnSpeed": 0.6,
                    "turnAcceleration": 0.1,
                    "reverseSpeedPercentage": 1
                  },
                  "attachment_slot1": {
                    "x": -12, "y": 14, "idleDir": 0, "idleDirReversing": 0,
                    "onCreateSpawnUnitOf": "modEmptySlot",
                    "lockRotation": true, "redirectDamageToParent": true, "redirectDamageToParent_shieldOnly": true
                  },
                  "attachment_slot2": {
                    "x": 12, "y": 14, "idleDir": 0, "idleDirReversing": 0,
                    "onCreateSpawnUnitOf": "modEmptySlot",
                    "lockRotation": true, "redirectDamageToParent": true, "redirectDamageToParent_shieldOnly": true
                  }
                }
            """.trimIndent(),
            "modHeavyGantry" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "modHeavyGantry",
                    "class": "CustomUnitMetadata",
                    "isBuilding": true,
                    "techLevel": 2,
                    "radius": 44,
                    "displayRadius": 44,
                    "footprint": "-2,-2,2,2",
                    "constructionFootprint": "-2,-2,2,4",
                    "maxHp": 7200,
                    "mass": 90000,
                    "price": 9500,
                    "buildSpeed": 0.0004,
                    "fogOfWarSightRange": 16,
                    "exitProfile": "NATIVE_EXPERIMENTAL",
                    "productionUnits": "modScoutTank,modCarrierChassis"
                  },
                  "graphics": { "total_frames": 1, "image": "base.png", "image_wreak": "dead.png" },
                  "movement": { "movementType": "NONE", "moveSpeed": 0, "maxTurnSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "turnAcceleration": 0 }
                }
            """.trimIndent(),
            "modTurretT1" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "modTurretT1",
                    "class": "CustomUnitMetadata",
                    "isBuilding": true,
                    "radius": 18,
                    "displayRadius": 18,
                    "footprint": "0,0,1,1",
                    "constructionFootprint": "0,0,1,1",
                    "buildingToFootprintOffsetX": 20,
                    "buildingToFootprintOffsetY": 20,
                    "mass": 9000,
                    "techLevel": 1,
                    "maxHp": 700,
                    "price": 500,
                    "buildSpeed": 0.002,
                    "fogOfWarSightRange": 16
                  },
                  "graphics": { "total_frames": 1, "image": "base.png", "image_turret": "turret.png", "image_wreak": "dead.png" },
                  "movement": { "movementType": "NONE", "moveSpeed": 0, "maxTurnSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "turnAcceleration": 0 },
                  "attack": { "canAttack": true, "canAttackFlyingUnits": false, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "turretSize": 18, "turretTurnSpeed": 6, "maxAttackRange": 170, "shootDelay": 40 },
                  "weapons": [ { "name": "1", "x": 0, "y": 0, "projectile": "1" } ],
                  "projectiles": [ { "name": "1", "directDamage": 30, "life": 60, "speed": 5 } ],
                  "actions": [
                    { "name": "upgradeT2", "convertTo": "modTurretT2", "price": 700, "buildSpeed": 0.05, "displayType": "upgrade" }
                  ]
                }
            """.trimIndent(),
            "modTurretT2" to """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "modTurretT2",
                    "class": "CustomUnitMetadata",
                    "isBuilding": true,
                    "radius": 18,
                    "displayRadius": 18,
                    "footprint": "0,0,1,1",
                    "constructionFootprint": "0,0,1,1",
                    "buildingToFootprintOffsetX": 20,
                    "buildingToFootprintOffsetY": 20,
                    "mass": 9000,
                    "techLevel": 2,
                    "maxHp": 1300,
                    "price": 1200,
                    "buildSpeed": 0.001,
                    "fogOfWarSightRange": 18
                  },
                  "graphics": { "total_frames": 1, "image": "base.png", "image_turret": "turret.png", "image_wreak": "dead.png" },
                  "movement": { "movementType": "NONE", "moveSpeed": 0, "maxTurnSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "turnAcceleration": 0 },
                  "attack": { "canAttack": true, "canAttackFlyingUnits": true, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "turretSize": 18, "turretTurnSpeed": 6, "maxAttackRange": 210, "shootDelay": 30 },
                  "weapons": [ { "name": "1", "x": 0, "y": 0, "projectile": "1" } ],
                  "projectiles": [ { "name": "1", "directDamage": 55, "life": 70, "speed": 6 } ]
                }
            """.trimIndent(),
        )

        withTempPack("mod.eng021.002", modUnits) { packDir ->
            val loaded = ContentLoader.loadContentPacks(listOf(packDir))
            val set = when (loaded) {
                is ContentResult.Success -> loaded.value
                is ContentResult.Failure -> fail("Custom mod pack failed to load: ${loaded.error}")
            }
            assertNotNull(ContentSetValidator.sealOf(set.units), "Composed pack must carry a validation seal")
            assertTrue(RepairBay.supports(set.units.getValue("modRepairDock")))
            assertTrue(ModularSpiderRules.supportsChassis(set.units.getValue("modCarrierChassis")))
            assertTrue(ModularSpiderRules.supportsModule(set.units.getValue("modEmptySlot")))
            assertTrue(ModularSpiderRules.supportsModule(set.units.getValue("modGunModule")))
            assertTrue(ExperimentalFactoryRules.supports(set.units.getValue("modHeavyGantry")))

            val map = openMap(water = false)
            val scenario = baseScenario(
                map = map,
                units = set.units,
                spawns = listOf(
                    UnitSpawn("dock", "p1", "modRepairDock", Position(120.0, 120.0), 0.0),
                    UnitSpawn("tank", "p1", "modScoutTank", Position(170.0, 120.0), 0.0),
                    UnitSpawn("carrier", "p1", "modCarrierChassis", Position(260.0, 140.0), 90.0),
                    UnitSpawn("gantry", "p1", "modHeavyGantry", Position(140.0, 300.0), 0.0),
                    UnitSpawn("turret", "p1", "modTurretT1", Position(340.0, 260.0), 0.0),
                ),
            )
            OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
                val ctx = host.context
                // 0. Custom repair dock: spawn damaged friendly tank nearby and confirm auto-repair.
                val spawnReceipt = host.submit(
                    SandboxCommandRequest(
                        sequence = 1L,
                        world = ctx.world,
                        generation = 1L,
                        batch = SandboxCommand.SpawnBatch(
                            listOf(
                                SandboxCommand.Deployment(
                                    "damaged",
                                    SandboxCommand.Spawn("modScoutTank", Position(190.0, 120.0), "p1", state = SandboxInitialState.DAMAGED),
                                ),
                            ),
                        ),
                    ),
                )
                assertEquals(SandboxCommandStatus.QUEUED, spawnReceipt.status, "Sandbox spawn failed: $spawnReceipt")
                host.advance(Step(0L, 1.0, "sim-tick"))
                assertEquals(SandboxCommandStatus.APPLIED, host.receipt(1L)?.status, "Receipt: ${host.receipt(1L)}")
                val damagedBefore = ctx.observePlayer(ctx.world, "p1").units
                    .single { it.unitId.startsWith("sandbox-batch:") && it.typeId == "modScoutTank" }
                val damagedHpBefore = checkNotNull(damagedBefore.health)
                assertTrue(damagedHpBefore < 600.0)
                // 1. Custom attachment chassis: select slot 1 and install custom gun module.
                assertIs<ActionResult.Accepted>(
                    ctx.submit(UnitAction("sel-1", "p1", "carrier", "selectSlot1", ctx.world)),
                )
                assertIs<ActionResult.Accepted>(
                    ctx.submit(UnitAction("inst-1", "p1", "carrier", "mountModGun", ctx.world)),
                )
                // 2. Custom heavy gantry: queue custom unit production.
                assertIs<ActionResult.Accepted>(
                    ctx.submit(ProduceAction("prod-1", "p1", "gantry", "modScoutTank", "a".repeat(32), ctx.world)),
                )
                // 3. Custom turret: queue upgrade from T1 -> T2.
                assertIs<ActionResult.Accepted>(
                    ctx.submit(UpgradeAction("upg-1", "p1", "turret", "upgradeT2", ctx.world)),
                )
                for (stepIndex in 1L..50L) {
                    host.advance(Step(stepIndex, 1.0, "sim-tick"))
                }
                val obs = ctx.observePlayer(ctx.world, "p1")
                val repairedAfter = obs.units.single { it.unitId == damagedBefore.unitId }
                assertTrue(checkNotNull(repairedAfter.health) > damagedHpBefore, "Custom repair dock must repair damaged ally")
                val carrier = obs.units.single { it.unitId == "carrier" }
                val slot1 = checkNotNull(carrier.attachmentOverview).slots.single { it.number == 1 }
                assertEquals("modGunModule", slot1.typeId)
                assertEquals(1f, slot1.progress)
                val upgraded = obs.units.single { it.unitId == "turret" }
                assertEquals("modTurretT2", upgraded.typeId)
                assertTrue(obs.units.any { it.unitId.startsWith("produced:") && it.typeId == "modScoutTank" })
            }
        }
    }

    @Test
    fun custom_submersible_carrier_produces_custom_amphibious_product_and_admits_custom_payload() {
        val coreSet = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadBuiltInCoreContentSet()).value
        val nautilus = coreSet.units.getValue("nautilusSubmarine")
        val nautilusSurface = coreSet.units.getValue("nautilusSubmarineSurface")
        val hoverTank = coreSet.units.getValue("hoverTank")
        val robotCrab = coreSet.units.getValue("robotCrab")

        val customProduct = UnitDefinition(
            id = "modAmphibHover",
            className = hoverTank.className,
            radius = 16.0,
            displayRadius = 16.0,
            totalFrames = hoverTank.totalFrames,
            imagePath = hoverTank.imagePath,
            imageScale = hoverTank.imageScale,
            movement = hoverTank.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 16,
            combat = hoverTank.combat?.copy(maxHp = 550.0),
            build = BuildProfile(420L, 0.05f),
            shadowImagePath = hoverTank.shadowImagePath,
        )
        val customPayload = UnitDefinition(
            id = "modDropDrone",
            className = robotCrab.className,
            radius = 11.0,
            displayRadius = 11.0,
            totalFrames = robotCrab.totalFrames,
            imagePath = robotCrab.imagePath,
            imageScale = robotCrab.imageScale,
            movement = robotCrab.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            combat = robotCrab.combat?.copy(maxHp = 320.0),
            build = BuildProfile(180L, 0.01f),
            maintenance = null,
            builder = null,
            mech = robotCrab.mech,
            groundHeight = robotCrab.groundHeight,
            customActions = null,
        )
        val customActionsSub = CustomActionsProfile(
            actions = checkNotNull(nautilus.customActions).actions.map { act ->
                when {
                    act.targetTypeId == "nautilusSubmarineSurface" -> act.copy(targetTypeId = "modSubCarrierSurface")
                    act.targetTypeId == "nautilusSubmarineLand" -> act.copy(targetTypeId = "modSubCarrierSurface")
                    act.targetTypeId == "nautilusSubmarine" -> act.copy(targetTypeId = "modSubCarrier")
                    act.groundLaunch != null -> act.copy(groundLaunch = act.groundLaunch.copy(payloadUnitTypeId = "modDropDrone"))
                    else -> act
                }
            },
            automaticCooldown = nautilus.customActions.automaticCooldown,
        )
        val customActionsSurf = CustomActionsProfile(
            actions = checkNotNull(nautilusSurface.customActions).actions.map { act ->
                when {
                    act.targetTypeId == "nautilusSubmarine" -> act.copy(targetTypeId = "modSubCarrier")
                    act.targetTypeId == "nautilusSubmarineLand" -> act.copy(targetTypeId = "modSubCarrierSurface")
                    act.targetTypeId == "nautilusSubmarineSurface" -> act.copy(targetTypeId = "modSubCarrierSurface")
                    act.groundLaunch != null -> act.copy(groundLaunch = act.groundLaunch.copy(payloadUnitTypeId = "modDropDrone"))
                    else -> act
                }
            },
            automaticCooldown = nautilusSurface.customActions.automaticCooldown,
        )
        val customSub = UnitDefinition(
            id = "modSubCarrier",
            className = nautilus.className,
            radius = 48.0,
            displayRadius = 48.0,
            totalFrames = nautilus.totalFrames,
            imagePath = nautilus.imagePath,
            imageScale = nautilus.imageScale,
            movement = nautilus.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 20,
            combat = nautilus.combat?.copy(maxHp = 9500.0),
            build = BuildProfile(15_000L, 0.0005f),
            production = ProductionProfile(listOf("modAmphibHover"), FactoryExitProfile.CUSTOM_NAUTILUS, 2f),
            transport = TransportProfile.NAUTILUS_SUBMERGED,
            customActions = customActionsSub,
            energy = nautilus.energy,
            shadowImagePath = nautilus.shadowImagePath,
        )
        val customSurf = UnitDefinition(
            id = "modSubCarrierSurface",
            className = nautilusSurface.className,
            radius = 48.0,
            displayRadius = 48.0,
            totalFrames = nautilusSurface.totalFrames,
            imagePath = nautilusSurface.imagePath,
            imageScale = nautilusSurface.imageScale,
            movement = nautilusSurface.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 20,
            combat = nautilusSurface.combat?.copy(maxHp = 9500.0),
            build = BuildProfile(15_000L, 0.0005f),
            production = ProductionProfile(listOf("modAmphibHover"), FactoryExitProfile.CUSTOM_NAUTILUS, 2f),
            transport = nautilusSurface.transport,
            customActions = customActionsSurf,
            energy = nautilusSurface.energy,
            mech = nautilusSurface.mech,
            shadowImagePath = nautilusSurface.shadowImagePath,
        )

        assertTrue(NautilusRules.supports(customSub))
        assertTrue(NautilusRules.supports(customSurf))
        assertTrue(NautilusRules.acceptsProduct(customProduct))
        assertTrue(ScoutBotRules.supportsPayload(customPayload))

        val defs = mapOf(
            customSub.id to customSub,
            customSurf.id to customSurf,
            customProduct.id to customProduct,
            customPayload.id to customPayload,
        )
        val map = openMap(water = true)
        val scenario = baseScenario(
            map = map,
            units = defs,
            spawns = listOf(UnitSpawn("carrier", "p1", customSub.id, Position(240.0, 240.0), 0.0, height = -10.0)),
        )
        val ctx = when (val init = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> init.context
            is InitResult.Rejected -> fail("Custom submersible carrier scenario rejected: ${init.error}")
        }
        try {
            assertIs<ActionResult.Accepted>(
                ctx.submit(ProduceAction("p-amphib", "p1", "carrier", "modAmphibHover", "b".repeat(32), ctx.world)),
            )
            for (stepIndex in 1L..25L) {
                ctx.advance(Step(stepIndex, 1.0, "sim-tick"))
            }
            val obs = ctx.observePlayer(ctx.world, "p1")
            val carrier = obs.units.single { it.unitId == "carrier" }
            assertTrue(
                carrier.transport?.passengerTypeIds?.contains("modAmphibHover") == true,
                "Submerged custom carrier must retain produced unit inside its bay",
            )
        } finally {
            ctx.close()
        }

        // Surface (HOVER) custom carrier must directly release produced unit (no hardcoded "nautilusSubmarineSurface" check),
        // AND ground-launch payload must retain explicit payloadUnitTypeId even if carrier converts before impact.
        val surfLaunchOnly = CustomActionsProfile(
            actions = customActionsSurf.actions.map { act ->
                if (act.groundLaunch != null) act.copy(visible = true, rate = 1f) else act
            },
            automaticCooldown = customActionsSurf.automaticCooldown,
        )
        val subNoLaunch = CustomActionsProfile(
            actions = customActionsSub.actions.filter { it.groundLaunch == null },
            automaticCooldown = customActionsSub.automaticCooldown,
        )
        val surfWithLaunch = UnitDefinition(
            id = customSurf.id,
            className = customSurf.className,
            radius = customSurf.radius,
            displayRadius = customSurf.displayRadius,
            totalFrames = customSurf.totalFrames,
            imagePath = customSurf.imagePath,
            imageScale = customSurf.imageScale,
            movement = customSurf.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = customSurf.fogOfWarSightRange,
            combat = customSurf.combat,
            build = customSurf.build,
            production = customSurf.production,
            transport = customSurf.transport,
            customActions = surfLaunchOnly,
            energy = customSurf.energy,
            mech = customSurf.mech,
            shadowImagePath = customSurf.shadowImagePath,
        )
        val subWithoutLaunch = UnitDefinition(
            id = customSub.id,
            className = customSub.className,
            radius = customSub.radius,
            displayRadius = customSub.displayRadius,
            totalFrames = customSub.totalFrames,
            imagePath = customSub.imagePath,
            imageScale = customSub.imageScale,
            movement = customSub.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = customSub.fogOfWarSightRange,
            combat = customSub.combat,
            build = customSub.build,
            production = customSub.production,
            transport = customSub.transport,
            customActions = subNoLaunch,
            energy = customSub.energy,
            shadowImagePath = customSub.shadowImagePath,
        )
        val surfaceScenario = baseScenario(
            map = openMap(water = true),
            units = mapOf(
                surfWithLaunch.id to surfWithLaunch,
                subWithoutLaunch.id to subWithoutLaunch,
                customProduct.id to customProduct,
                customPayload.id to customPayload,
            ),
            spawns = listOf(UnitSpawn("carrier", "p1", surfWithLaunch.id, Position(240.0, 240.0), 0.0, height = 0.0)),
        )
        val surfCtx = when (val init = SimulationContext.initialize(surfaceScenario)) {
            is InitResult.Accepted -> init.context
            is InitResult.Rejected -> fail("Surface custom carrier scenario rejected: ${init.error}")
        }
        try {
            assertIs<ActionResult.Accepted>(
                surfCtx.submit(ProduceAction("p-surf", "p1", "carrier", "modAmphibHover", "c".repeat(32), surfCtx.world)),
            )
            // Launch custom payload toward (320, 240), then immediately dive to form without groundLaunch.
            val launchActionName = surfLaunchOnly.actions.first { it.groundLaunch != null }.name
            assertIs<ActionResult.Accepted>(
                surfCtx.submit(UnitAction("launch-1", "p1", "carrier", launchActionName, surfCtx.world, target = Position(320.0, 240.0))),
            )
            for (stepIndex in 1L..25L) {
                surfCtx.advance(Step(stepIndex, 1.0, "sim-tick"))
            }
            val obsAfterProduce = surfCtx.observePlayer(surfCtx.world, "p1")
            assertTrue(
                obsAfterProduce.units.any { it.unitId.startsWith("produced:") && it.typeId == "modAmphibHover" },
                "Surface HOVER custom carrier must release produced unit directly onto the world",
            )
            // Submit dive while payload projectiles are in flight (or if already spawned, verify modDropDrone exists).
            surfCtx.submit(UnitAction("dive-1", "p1", "carrier", "dive", surfCtx.world))
            for (stepIndex in 26L..320L) {
                surfCtx.advance(Step(stepIndex, 1.0, "sim-tick"))
            }
            val finalObs = surfCtx.observePlayer(surfCtx.world, "p1")
            assertTrue(
                finalObs.units.any { it.typeId == "modDropDrone" },
                "Custom ground-launch payload must spawn modDropDrone without falling back to robotCrab",
            )
        } finally {
            surfCtx.close()
        }
    }

    @Test
    fun reviewer_security_regressions_interception_custom_actions_scout_builder_factory_upgrade_and_slot_refund() {
        val coreSet = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadBuiltInCoreContentSet()).value
        val nautilus = coreSet.units.getValue("nautilusSubmarine")
        val robotCrab = coreSet.units.getValue("robotCrab")
        val map = openMap(water = true)

        // [Blocking-1] Nautilus with invalid interception range must be rejected (no !nautilus exemption).
        val nautilusCombat = checkNotNull(nautilus.combat)
        val badInterceptionWeapons = checkNotNull(nautilusCombat.namedWeapons).ordered.map { w ->
            if (w.interception != null) w.copy(interception = w.interception.copy(landingRange = Float.NaN)) else w
        }
        val badNautilus = UnitDefinition(
            id = "badNautilus",
            className = nautilus.className,
            radius = nautilus.radius,
            displayRadius = nautilus.displayRadius,
            totalFrames = nautilus.totalFrames,
            imagePath = nautilus.imagePath,
            imageScale = nautilus.imageScale,
            movement = nautilus.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = nautilus.fogOfWarSightRange,
            combat = nautilusCombat.copy(namedWeapons = WeaponCatalog(badInterceptionWeapons)),
            build = nautilus.build,
            production = nautilus.production,
            transport = nautilus.transport,
            customActions = nautilus.customActions,
            energy = nautilus.energy,
        )
        val rejIntercept = SimulationContext.initialize(
            baseScenario(map, coreSet.units + ("badNautilus" to badNautilus), listOf(UnitSpawn("n1", "p1", "badNautilus", Position(200.0, 200.0), 0.0, -10.0))),
        )
        assertEquals("unsupported-naval-interception", assertIs<InitResult.Rejected>(rejIntercept).error.code)

        // [Blocking-2] Nautilus with invalid automaticCooldown > 60f must be rejected by CustomUnitActions.supports.
        val badCooldownNautilus = UnitDefinition(
            id = "badCooldownNautilus",
            className = nautilus.className,
            radius = nautilus.radius,
            displayRadius = nautilus.displayRadius,
            totalFrames = nautilus.totalFrames,
            imagePath = nautilus.imagePath,
            imageScale = nautilus.imageScale,
            movement = nautilus.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = nautilus.fogOfWarSightRange,
            combat = nautilus.combat,
            build = nautilus.build,
            production = nautilus.production,
            transport = nautilus.transport,
            customActions = CustomActionsProfile(checkNotNull(nautilus.customActions).actions, automaticCooldown = 120f),
            energy = nautilus.energy,
        )
        val rejAction = SimulationContext.initialize(
            baseScenario(map, coreSet.units + ("badCooldownNautilus" to badCooldownNautilus), listOf(UnitSpawn("n2", "p1", "badCooldownNautilus", Position(200.0, 200.0), 0.0, -10.0))),
        )
        assertEquals("unsupported-unit-actions", assertIs<InitResult.Rejected>(rejAction).error.code)

        // [Blocking-3] SCOUT_BOT with non-empty buildingTypeIds or NaN buildingRangeBonus must be rejected.
        val badScout = UnitDefinition(
            id = "badScout",
            className = robotCrab.className,
            radius = robotCrab.radius,
            displayRadius = robotCrab.displayRadius,
            totalFrames = robotCrab.totalFrames,
            imagePath = robotCrab.imagePath,
            imageScale = robotCrab.imageScale,
            movement = robotCrab.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = robotCrab.fogOfWarSightRange,
            combat = robotCrab.combat,
            build = robotCrab.build,
            builder = checkNotNull(robotCrab.builder).let { b ->
                BuilderProfile(
                    buildingTypeIds = listOf("nonExistent"),
                    range = b.range,
                    preparation = b.preparation,
                    decay = b.decay,
                    repairRate = b.repairRate,
                    buildSpeedMultiplier = b.buildSpeedMultiplier,
                    mainNanoTurret = b.mainNanoTurret,
                    buildingRangeBonus = Float.NaN,
                )
            },
            maintenance = MaintenanceProfile.SCOUT_BOT,
            mech = robotCrab.mech,
            groundHeight = robotCrab.groundHeight,
            customActions = robotCrab.customActions,
        )
        val rejScout = SimulationContext.initialize(
            baseScenario(openMap(water = false), coreSet.units + ("badScout" to badScout), listOf(UnitSpawn("s1", "p1", "badScout", Position(200.0, 200.0), 0.0))),
        )
        assertTrue(assertIs<InitResult.Rejected>(rejScout).error.code.startsWith("unsupported-"))

        // [Advisory-1] Java 8 Map default mutation methods on sealed map must throw UnsupportedOperationException.
        @Suppress("UNCHECKED_CAST")
        val mutableView = coreSet.units as MutableMap<String, UnitDefinition>
        val tank = coreSet.units.getValue("c_tank")
        assertFailsWith<UnsupportedOperationException> { mutableView.putIfAbsent("c_tank", tank) }
        assertFailsWith<UnsupportedOperationException> { mutableView.replace("c_tank", tank) }
        assertFailsWith<UnsupportedOperationException> { mutableView.remove("nonExistentKey", tank) }

        // [Advisory-2] Upgrade cycle error attribution must report an actual cycle participant node, not an unrelated first key.
        withTempPack(
            "mod.cycle.attribution",
            linkedMapOf(
                "aa_unrelatedTank" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "name": "aa_unrelatedTank", "class": "CustomUnitMetadata", "price": 400, "maxHp": 400, "mass": 3000, "radius": 14, "displayRadius": 14, "buildSpeed": 0.002, "fogOfWarSightRange": 15 },
                      "graphics": { "total_frames": 1, "image": "base.png" },
                      "movement": { "movementType": "LAND", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 3.0, "turnAcceleration": 0.2 }
                    }
                """.trimIndent(),
                "zz_cycleA" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "name": "zz_cycleA", "class": "CustomUnitMetadata", "price": 500, "maxHp": 500, "mass": 5000, "radius": 18, "displayRadius": 18, "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1", "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20, "buildSpeed": 0.002, "fogOfWarSightRange": 15, "techLevel": 1 },
                      "graphics": { "total_frames": 1, "image": "base.png", "image_turret": "turret.png" },
                      "attack": { "canAttack": true, "canAttackFlyingUnits": false, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "maxAttackRange": 150, "shootDelay": 40, "turretSize": 12, "turretTurnSpeed": 4 },
                      "weapons": [ { "name": "1", "x": 0, "y": 0, "projectile": "1" } ],
                      "projectiles": [ { "name": "1", "directDamage": 20, "life": 60, "speed": 5 } ],
                      "actions": [ { "name": "up", "convertTo": "zz_cycleB", "price": 100, "buildSpeed": 0.05, "displayType": "upgrade" } ],
                      "movement": { "movementType": "NONE", "moveSpeed": 0, "maxTurnSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "turnAcceleration": 0 }
                    }
                """.trimIndent(),
                "zz_cycleB" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "name": "zz_cycleB", "class": "CustomUnitMetadata", "price": 600, "maxHp": 500, "mass": 5000, "radius": 18, "displayRadius": 18, "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1", "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20, "buildSpeed": 0.002, "fogOfWarSightRange": 15, "techLevel": 2 },
                      "graphics": { "total_frames": 1, "image": "base.png", "image_turret": "turret.png" },
                      "attack": { "canAttack": true, "canAttackFlyingUnits": false, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "maxAttackRange": 150, "shootDelay": 40, "turretSize": 12, "turretTurnSpeed": 4 },
                      "weapons": [ { "name": "1", "x": 0, "y": 0, "projectile": "1" } ],
                      "projectiles": [ { "name": "1", "directDamage": 20, "life": 60, "speed": 5 } ],
                      "actions": [ { "name": "down", "convertTo": "zz_cycleA", "price": 100, "buildSpeed": 0.05, "displayType": "upgrade" } ],
                      "movement": { "movementType": "NONE", "moveSpeed": 0, "maxTurnSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "turnAcceleration": 0 }
                    }
                """.trimIndent(),
            ),
        ) { packDir ->
            val err = assertIs<ContentResult.Failure>(ContentLoader.loadContentPacks(listOf(packDir))).error
            assertEquals(ContentErrorCode.UNSUPPORTED_FEATURE, err.code)
            assertTrue(err.objectRef == "zz_cycleA" || err.objectRef == "zz_cycleB", "Expected actual cycle node, got: ${err.objectRef}")
        }

        // [Blocking-4] Native sea factory upgrading to AuthoredBuilding T2 must NOT be sealed and must fail identically.
        val seaT1 = coreSet.units.getValue("seaFactory")
        val authoredT2 = UnitDefinition(
            id = "authoredSeaT2",
            className = "AuthoredBuilding",
            radius = 25.0,
            displayRadius = 25.0,
            totalFrames = 1,
            imagePath = seaT1.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            durability = DurabilityProfile(1000.0, null),
            building = BuildingProfile(BuildingFootprint(-1, -1, 1, 1), placementFootprint = BuildingFootprint(-1, -1, 1, 3), foundationMovementType = MovementType.WATER),
            construction = ConstructionProfile(1200L, 0.001f),
            production = ProductionProfile(listOf("gunBoat"), FactoryExitProfile.NATIVE_SEA, 1f),
            techLevel = 2,
        )
        assertFalse(NativeFactoryRules.supportsSeaFactory(authoredT2))
        assertFalse(NativeFactoryRules.supportsByExitProfile(FactoryExitProfile.NATIVE_SEA, authoredT2))
        // AuthoredBuilding upgrade with nonzero completionCredits must be rejected by AuthorFactoryRules.upgrade.
        val authoredT1WithRefund = UnitDefinition(
            id = "authoredSeaT1",
            className = "AuthoredBuilding",
            radius = 25.0,
            displayRadius = 25.0,
            totalFrames = 1,
            imagePath = seaT1.imagePath,
            imageScale = 1.0,
            movement = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = 15,
            durability = DurabilityProfile(1000.0, null),
            building = BuildingProfile(BuildingFootprint(-1, -1, 1, 1), placementFootprint = BuildingFootprint(-1, -1, 1, 3), foundationMovementType = MovementType.WATER),
            construction = ConstructionProfile(600L, 0.001f),
            production = ProductionProfile(listOf("gunBoat"), FactoryExitProfile.NATIVE_SEA, 1f),
            upgrades = UpgradeProfile(listOf(UpgradeActionProfile("authoredSeaT2", "authoredSeaT2", 0L, 0.01f, completionCredits = 100L))),
            techLevel = 1,
        )
        assertFalse(AuthorFactoryRules.upgrade(authoredT1WithRefund, authoredT2))

        // [Advisory-3] Attachment module refund exceeding install cost must be rejected at composition time.
        withTempPack(
            "mod.bad.slot.refund",
            linkedMapOf(
                "badEmpty" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "mass": 90000, "name": "badEmpty", "class": "CustomUnitMetadata", "price": 500, "maxHp": 1200, "radius": 12, "selfRegenRate": 1200, "isUnselectable": true, "canNotBeDirectlyAttacked": true, "fogOfWarSightRange": 6 },
                      "graphics": { "image": "slot.png", "total_frames": 1 },
                      "actions": [ { "name": "mountExploit", "convertTo": "badMod", "price": 500, "buildSpeed": 0, "setBuilt": 0 } ]
                    }
                """.trimIndent(),
                "badMod" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "mass": 10000, "name": "badMod", "class": "CustomUnitMetadata", "price": 500, "maxHp": 1200, "radius": 12, "isUnselectable": true, "selfBuildRate": 0.05, "fogOfWarSightRange": 6 },
                      "graphics": { "image": "slot.png", "total_frames": 1 },
                      "actions": [
                        { "name": "cancel", "convertTo": "badEmpty", "refundCredits": 9999, "addAllActionCooldownsTime": 60 },
                        { "name": "reclaim", "convertTo": "badEmpty", "buildSpeed": 90, "refundCredits": 250 }
                      ]
                    }
                """.trimIndent(),
            ),
        ) { packDir ->
            val err = assertIs<ContentResult.Failure>(ContentLoader.loadContentPacks(listOf(packDir))).error
            assertEquals(ContentErrorCode.UNSUPPORTED_FEATURE, err.code)
            assertEquals("badMod", err.objectRef)
        }
    }

    @Test
    fun adr017_experimental_factory_still_excludes_experimental_gunships_from_production_menu() {
        val coreSet = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadBuiltInCoreContentSet()).value
        val expFactory = coreSet.units.getValue("experimentalLandFactory")
        assertTrue(ExperimentalFactoryRules.supports(expFactory))
        for (forbidden in listOf("experimentalGunship", "experimentalGunshipLanded")) {
            val bad = UnitDefinition(
                id = "customExpFactory",
                className = expFactory.className,
                radius = 45.0,
                displayRadius = 45.0,
                totalFrames = expFactory.totalFrames,
                imagePath = expFactory.imagePath,
                imageScale = expFactory.imageScale,
                movement = expFactory.movement,
                retainedUnconsumed = emptySet(),
                fogOfWarSightRange = expFactory.fogOfWarSightRange,
                durability = expFactory.durability,
                building = expFactory.building,
                construction = expFactory.construction,
                production = ProductionProfile(listOf("heavyTank", forbidden), FactoryExitProfile.NATIVE_EXPERIMENTAL, 1f),
                techLevel = 2,
            )
            assertFalse(ExperimentalFactoryRules.supports(bad), "Must reject $forbidden per ADR-017")
        }
    }

    @Test
    fun bad_references_cyclic_delay_links_and_upgrade_arbitrage_cycles_are_rejected() {
        // 1. Cyclic linkDelayWithTurret rejected at pack load.
        withTempPack(
            "mod.bad.delay",
            mapOf(
                "cyclicTank" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "name": "cyclicTank", "class": "CustomUnitMetadata", "price": 500, "maxHp": 400, "mass": 3000, "radius": 14, "displayRadius": 14, "buildSpeed": 0.002, "fogOfWarSightRange": 15 },
                      "graphics": { "total_frames": 1, "image": "base.png", "image_turret": "turret.png" },
                      "attack": { "canAttack": true, "canAttackFlyingUnits": false, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "maxAttackRange": 150, "shootDelay": 40, "turretSize": 10, "turretTurnSpeed": 4 },
                      "weapons": [
                        { "name": "1", "x": 0, "y": 0, "projectile": "1", "linkDelayWithTurret": "2" },
                        { "name": "2", "x": 4, "y": 0, "projectile": "1", "linkDelayWithTurret": "1" }
                      ],
                      "projectiles": [
                        { "name": "1", "directDamage": 20, "life": 60, "speed": 5 }
                      ],
                      "movement": { "movementType": "LAND", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 3.0, "turnAcceleration": 0.2 }
                    }
                """.trimIndent(),
            ),
        ) { packDir ->
            val result = ContentLoader.loadContentPacks(listOf(packDir))
            val err = assertIs<ContentResult.Failure>(result).error
            assertEquals(ContentErrorCode.UNSUPPORTED_FEATURE, err.code, "Got: $err")
        }

        // 2. Bad convertTo reference rejected at pack composition.
        withTempPack(
            "mod.bad.ref",
            mapOf(
                "brokenConvert" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "name": "brokenConvert", "class": "CustomUnitMetadata", "price": 500, "maxHp": 400, "mass": 3000, "radius": 14, "displayRadius": 14, "buildSpeed": 0.002, "fogOfWarSightRange": 15 },
                      "graphics": { "total_frames": 1, "image": "base.png" },
                      "actions": [
                        { "name": "swap", "convertTo": "nonExistentTarget", "buildSpeed": 0.05 }
                      ],
                      "movement": { "movementType": "LAND", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 3.0, "turnAcceleration": 0.2 }
                    }
                """.trimIndent(),
            ),
        ) { packDir ->
            val result = ContentLoader.loadContentPacks(listOf(packDir))
            val err = assertIs<ContentResult.Failure>(result).error
            assertEquals(ContentErrorCode.BAD_REFERENCE, err.code, "Got: $err")
        }

        // 3. Negative-net-cost upgrade arbitrage cycle rejected at pack composition.
        withTempPack(
            "mod.bad.arbitrage",
            mapOf(
                "arbA" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "name": "arbA", "class": "CustomUnitMetadata", "price": 500, "maxHp": 500, "mass": 5000, "radius": 18, "displayRadius": 18, "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1", "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20, "buildSpeed": 0.002, "fogOfWarSightRange": 15, "techLevel": 1 },
                      "graphics": { "total_frames": 1, "image": "base.png", "image_turret": "turret.png" },
                      "attack": { "canAttack": true, "canAttackFlyingUnits": false, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "maxAttackRange": 150, "shootDelay": 40, "turretSize": 12, "turretTurnSpeed": 4 },
                      "weapons": [ { "name": "1", "x": 0, "y": 0, "projectile": "1" } ],
                      "projectiles": [ { "name": "1", "directDamage": 20, "life": 60, "speed": 5 } ],
                      "actions": [ { "name": "up", "convertTo": "arbB", "price": 100, "buildSpeed": 0.05, "displayType": "upgrade" } ],
                      "movement": { "movementType": "NONE", "moveSpeed": 0, "maxTurnSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "turnAcceleration": 0 }
                    }
                """.trimIndent(),
                "arbB" to """
                    {
                      "format": "rw-reforge.unit.v2",
                      "core": { "name": "arbB", "class": "CustomUnitMetadata", "price": 600, "maxHp": 500, "mass": 5000, "radius": 18, "displayRadius": 18, "isBuilding": true, "footprint": "0,0,1,1", "constructionFootprint": "0,0,1,1", "buildingToFootprintOffsetX": 20, "buildingToFootprintOffsetY": 20, "buildSpeed": 0.002, "fogOfWarSightRange": 15, "techLevel": 2 },
                      "graphics": { "total_frames": 1, "image": "base.png", "image_turret": "turret.png" },
                      "attack": { "canAttack": true, "canAttackFlyingUnits": false, "canAttackLandUnits": true, "canAttackUnderwaterUnits": false, "maxAttackRange": 150, "shootDelay": 40, "turretSize": 12, "turretTurnSpeed": 4 },
                      "weapons": [ { "name": "1", "x": 0, "y": 0, "projectile": "1" } ],
                      "projectiles": [ { "name": "1", "directDamage": 20, "life": 60, "speed": 5 } ],
                      "actions": [ { "name": "down", "convertTo": "arbA", "price": 0, "addResources": "credits=150", "buildSpeed": 0.05, "displayType": "upgrade" } ],
                      "movement": { "movementType": "NONE", "moveSpeed": 0, "maxTurnSpeed": 0, "moveAccelerationSpeed": 0, "moveDecelerationSpeed": 0, "turnAcceleration": 0 }
                    }
                """.trimIndent(),
            ),
        ) { packDir ->
            val result = ContentLoader.loadContentPacks(listOf(packDir))
            val err = assertIs<ContentResult.Failure>(result).error
            assertEquals(ContentErrorCode.UNSUPPORTED_FEATURE, err.code, "Got: $err")
        }
    }

    @Test
    fun sealed_content_set_hits_o1_fast_path_and_derived_copies_fall_back_to_full_validation() {
        val coreSet = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadBuiltInCoreContentSet()).value
        val seal = ContentSetValidator.sealOf(coreSet.units)
        assertNotNull(seal, "Built-in reforge:core LoadedContentSet must carry an unforgeable seal")
        assertTrue(seal.validatedUpgradeGraph, "Complete reforge:core upgrade graph must be sealed")

        // In-place mutation must fail with UnsupportedOperationException.
        @Suppress("UNCHECKED_CAST")
        assertFailsWith<UnsupportedOperationException> { (coreSet.units as MutableMap<String, UnitDefinition>).clear() }

        val map = openMap(water = false)
        val beforeHits = ContentSetValidator.sealedFastPathHits
        val sealedScenario = baseScenario(
            map = map,
            units = coreSet.units,
            spawns = listOf(UnitSpawn("t1", "p1", "c_tank", Position(120.0, 120.0), 0.0)),
        )
        val ctx = when (val init = SimulationContext.initialize(sealedScenario)) {
            is InitResult.Accepted -> init.context
            is InitResult.Rejected -> fail("Sealed reforge:core scenario rejected: ${init.error}")
        }
        ctx.close()
        assertEquals(beforeHits + 1L, ContentSetValidator.sealedFastPathHits, "Sealed map must hit O(1) fast path")

        // Derived copy loses seal and falls back to full validation.
        val derivedCopy = LinkedHashMap(coreSet.units)
        assertNull(ContentSetValidator.sealOf(derivedCopy), "Derived copy must NOT retain seal")
        val hitsBeforeDerived = ContentSetValidator.sealedFastPathHits
        val tank = coreSet.units.getValue("c_tank")
        val turretA = NamedWeaponDefinition(
            "a", "1", checkNotNull(tank.combat).projectile, TurretMount(), 30.0, 10.0, 3.0, 0.2, null, 1.0,
            linkDelayWithTurret = "b",
        )
        val turretB = turretA.copy(name = "b", linkDelayWithTurret = "a")
        val evilCyclic = UnitDefinition(
            id = "evilCyclic",
            className = tank.className,
            radius = tank.radius,
            displayRadius = tank.displayRadius,
            totalFrames = tank.totalFrames,
            imagePath = tank.imagePath,
            imageScale = tank.imageScale,
            movement = tank.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = tank.fogOfWarSightRange,
            combat = tank.combat.copy(namedWeapons = WeaponCatalog(listOf(turretA, turretB))),
        )
        val derivedWithEvil = coreSet.units + ("evilCyclic" to evilCyclic)
        assertNull(ContentSetValidator.sealOf(derivedWithEvil))
        val rejected = SimulationContext.initialize(sealedScenario.copy(unitDefinitions = derivedWithEvil))
        assertEquals("unsupported-combat", assertIs<InitResult.Rejected>(rejected).error.code)
        assertEquals(hitsBeforeDerived, ContentSetValidator.sealedFastPathHits, "Unsealed derived map must not hit fast path")

        // Zero-refund upgrade cycle injected into derived copy is also caught by UpgradeRules + ContentSetValidator.
        val turret = coreSet.units.getValue("c_turret_t1")
        val cycleA = UnitDefinition(
            id = "cycleA",
            className = turret.className,
            radius = turret.radius,
            displayRadius = turret.displayRadius,
            totalFrames = turret.totalFrames,
            imagePath = turret.imagePath,
            imageScale = turret.imageScale,
            movement = turret.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = turret.fogOfWarSightRange,
            combat = turret.combat,
            durability = turret.durability,
            building = turret.building,
            construction = turret.construction,
            upgrades = UpgradeProfile(listOf(UpgradeActionProfile("toB", "cycleB", 100L, 0.05f, completionCredits = 0L))),
        )
        val cycleB = UnitDefinition(
            id = "cycleB",
            className = turret.className,
            radius = turret.radius,
            displayRadius = turret.displayRadius,
            totalFrames = turret.totalFrames,
            imagePath = turret.imagePath,
            imageScale = turret.imageScale,
            movement = turret.movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = turret.fogOfWarSightRange,
            combat = turret.combat,
            durability = turret.durability,
            building = turret.building,
            construction = turret.construction,
            upgrades = UpgradeProfile(listOf(UpgradeActionProfile("toA", "cycleA", 100L, 0.05f, completionCredits = 0L))),
        )
        val rejectedCycle = SimulationContext.initialize(
            sealedScenario.copy(unitDefinitions = coreSet.units + mapOf("cycleA" to cycleA, "cycleB" to cycleB)),
        )
        assertEquals("unsupported-upgrade", assertIs<InitResult.Rejected>(rejectedCycle).error.code)
    }
}
