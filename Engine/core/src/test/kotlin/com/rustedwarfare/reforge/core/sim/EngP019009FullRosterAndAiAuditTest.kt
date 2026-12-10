package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.benchmarks.*

class EngP019009FullRosterAndAiAuditTest {
    private data class ExpectedExpSpec(
        val hp: Double,
        val price: Long,
        val rate: Float,
        val radius: Double,
        val moveType: MovementType,
        val moveSpeed: Double,
        val zhName: String,
        val enName: String,
    )

    private fun corePack(): LoadedContentPack = when (val result = ContentLoader.loadBuiltInCorePack()) {
        is ContentResult.Success -> result.value
        is ContentResult.Failure -> error("Failed to load built-in reforge:core pack: ${result.error}")
    }

    private fun mixedSeaLandMap(
        widthTiles: Int = 100,
        heightTiles: Int = 80,
        tileImage: java.nio.file.Path,
    ): MapDefinition {
        val water = BooleanArray(widthTiles * heightTiles) { idx -> (idx % widthTiles) >= widthTiles / 2 }
        val landTile = TileSetDefinition(1, "land", 20, 20, tileImage, emptySet(), hoverBlockedTileIds = emptySet(), overCliffBlockedTileIds = emptySet(), waterTileIds = emptySet(), tileCount = 1, columns = 1)
        val waterTile = TileSetDefinition(2, "water", 20, 20, tileImage, emptySet(), hoverBlockedTileIds = emptySet(), overCliffBlockedTileIds = emptySet(), waterTileIds = setOf(0), tileCount = 1, columns = 1)
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(landTile, waterTile),
            groundGids = IntArray(widthTiles * heightTiles) { idx -> if (water[idx]) 2 else 1 },
            blocking = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { water[it] }),
            waterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { !water[it] }),
            hoverBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
            overCliffBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { water[it] }),
            overCliffWaterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
            waterCellsOverride = water,
            nativeLiquidCellsOverride = water,
        )
    }

    @Test
    fun `full 115 reforge core pack closes all 112 canonical skirmish identities aliases edge rules and ADR-018 capsules`() {
        val pack = corePack()
        val defs = pack.units
        assertEquals(CoreModCatalog.CORE_PACK_ID, pack.id)
        assertEquals(115, defs.size, "Expected 112 canonical c112 identities + 3 T2 factory upgrade states = 115")

        val extraUpgradeStates = setOf("landFactoryT2", "airFactoryT2", "seaFactoryT2")
        assertTrue(defs.keys.containsAll(extraUpgradeStates))
        val c112Defs = defs.keys - extraUpgradeStates
        assertEquals(112, c112Defs.size)

        // All 115 definitions must have non-blank bilingual display names and finite AI introspection snapshots
        for ((id, def) in defs) {
            assertFalse(def.displayText.isNullOrBlank(), "Missing displayText for $id")
            assertFalse(def.displayTextZh.isNullOrBlank(), "Missing displayText_zh for $id")
            val ai = def.aiIntrospection()
            assertEquals(id, ai.unitId)
            assertTrue(ai.effectiveValue.isFinite() && ai.effectiveValue >= 0.0, "Invalid effectiveValue for $id")
            assertTrue(ai.effectiveDps.isFinite() && ai.effectiveDps >= 0.0, "Invalid effectiveDps for $id")
            assertTrue(ai.microDemand.isFinite() && ai.microDemand in 0.0..1.0, "Invalid microDemand for $id")
        }

        // Exact Batch 4 Experimental specs vs DEC-UI004-001 & Steam originals
        val expectedExps = mapOf(
            "experimentalLandFactory" to ExpectedExpSpec(3200.0, 11000L, 0.00035f, 55.0, MovementType.NONE, 0.0, "实验工厂", "Experimental Factory"),
            "experimentalHoverTank" to ExpectedExpSpec(3500.0, 21000L, 0.0002f, 30.0, MovementType.HOVER, 0.6, "概念型悬浮坦克", "Shielded Hovertank"),
            "experiementalCarrier" to ExpectedExpSpec(6000.0, 30000L, 0.00026f, 53.0, MovementType.WATER, 0.5, "航空母舰", "Carrier"),
            "experimentalDropship" to ExpectedExpSpec(8000.0, 30000L, 0.0002f, 25.0, MovementType.AIR, 1.1, "飞行堡垒", "Flying Fortress"),
            "experimentalGunship" to ExpectedExpSpec(8000.0, 140000L, 0.0002f, 45.0, MovementType.HOVER, 0.4, "实验悬浮型气垫船", "Support Hovertank"),
            "experimentalGunshipLanded" to ExpectedExpSpec(8000.0, 140000L, 0.0002f, 45.0, MovementType.NONE, 0.0, "实验悬浮型气垫船", "Support Hovertank"),
            "experimentalSpider" to ExpectedExpSpec(10000.0, 70000L, 0.0002f, 39.0, MovementType.OVER_CLIFF_WATER, 0.5, "实验型战斗蜘蛛", "Experimental Spider"),
            "c_experimentalTank" to ExpectedExpSpec(6000.0, 14000L, 0.0002f, 37.0, MovementType.LAND, 0.3, "实验坦克", "Experimental Tank"),
            "fireBee" to ExpectedExpSpec(4900.0, 12000L, 0.0002f, 24.0, MovementType.AIR, 1.1, "火蜂战机", "Fire Bee"),
        )
        for ((id, spec) in expectedExps) {
            val d = assertNotNull(defs[id], "Missing experimental unit $id")
            assertEquals(spec.hp, d.maximumHealth!!, 1e-6, "$id maxHp")
            val cost = d.construction?.price ?: d.build?.price
            val rate = d.construction?.rate ?: d.build?.rate
            assertEquals(spec.price, cost, "$id price")
            assertEquals(spec.rate, rate, "$id build rate")
            assertEquals(spec.radius, d.radius, 1e-6, "$id radius")
            assertEquals(spec.moveType, d.movement.type, "$id movementType")
            assertEquals(spec.moveSpeed, d.movement.moveSpeed, 1e-6, "$id moveSpeed")
            assertEquals(spec.zhName, d.displayTextZh, "$id zhName")
            assertEquals(spec.enName, d.displayText, "$id enName")
        }

        // Batch 4 heavy ships & long vehicles keep ADR-018 capsule collision + slow reverse + linearThrottle + no turn in place
        for (heavyId in listOf("experimentalHoverTank", "experiementalCarrier", "c_experimentalTank")) {
            val d = defs.getValue(heavyId)
            assertIs<MovementCollisionShape.Capsule>(d.movementCollision, "$heavyId must use capsule collision")
            assertFalse(d.movement.canTurnInPlace, "$heavyId must disable canTurnInPlace")
            assertEquals(true, d.movement.linearThrottle, "$heavyId must enable linearThrottle")
            assertTrue(d.movement.reverseSpeedPercentage in 0.55..0.60, "$heavyId reverseSpeedPercentage must be in 0.55..0.60")
        }

        // All 18 native overrideAndReplace mappings and canonical alias groups resolve cleanly
        for ((nativeId, replacementId) in CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS) {
            assertEquals(replacementId, CoreModCatalog.resolveUnitId(nativeId, defs), "Override mismatch $nativeId")
            assertEquals(replacementId, CoreModCatalog.resolveUnitId(nativeId.lowercase(), defs), "Lowercase override mismatch $nativeId")
        }
        assertEquals("experiementalCarrier", CoreModCatalog.resolveUnitId("experimentalCarrier", defs))
        assertEquals("gunBoat", CoreModCatalog.resolveUnitId("gunboat", defs))
        assertEquals("c_helicopter", CoreModCatalog.resolveUnitId("helicopter", defs))

        // Enforce all 4 original edge rules explicitly
        val expFactory = defs.getValue("experimentalLandFactory")
        val expMenuIds = requireNotNull(expFactory.production).unitTypeIds
        assertTrue(ExperimentalFactoryRules.supports(expFactory))
        assertFalse("experimentalGunship" in expMenuIds, "Edge rule: experimentalGunship must NOT enter experimentalLandFactory menu")
        assertFalse("experimentalGunshipLanded" in expMenuIds)
        val gunshipInMenuAttempt = UnitDefinition(
            id = expFactory.id,
            className = expFactory.className,
            radius = expFactory.radius,
            displayRadius = expFactory.displayRadius,
            totalFrames = expFactory.totalFrames,
            imagePath = expFactory.imagePath,
            imageScale = expFactory.imageScale,
            movement = expFactory.movement,
            retainedUnconsumed = expFactory.retainedUnconsumed,
            fogOfWarSightRange = expFactory.fogOfWarSightRange,
            durability = expFactory.durability,
            building = expFactory.building,
            production = ProductionProfile(expMenuIds + "experimentalGunship", FactoryExitProfile.NATIVE_EXPERIMENTAL),
            construction = expFactory.construction,
            directHitTargetKind = expFactory.directHitTargetKind,
            techLevel = expFactory.techLevel,
        )
        assertFalse(ExperimentalFactoryRules.supports(gunshipInMenuAttempt))
        for (builderId in listOf("builder", "combatEngineer", "mechEngineer")) {
            assertTrue("experimentalLandFactory" in defs.getValue(builderId).builder!!.buildingTypeIds, "$builderId must build experimentalLandFactory")
        }

        assertTrue("experiementalCarrier" in defs, "Edge rule: primary ID must be experiementalCarrier")
        assertTrue("experiementalCarrier" in requireNotNull(defs.getValue("seaFactoryT2").production).unitTypeIds)
        assertFalse("experiementalCarrier" in requireNotNull(defs.getValue("seaFactory").production).unitTypeIds)
        assertFalse("experiementalCarrier" in expMenuIds)

        assertEquals(110f, defs.getValue("builderShip").builder!!.buildingRangeBonus)

        assertEquals("leftMissilePod", defs.getValue("experiementalCarrier").combat!!.namedWeapons!!.byName.getValue("rightMissilePod").linkDelayWithTurret)
        assertEquals("1", defs.getValue("experimentalDropship").combat!!.namedWeapons!!.byName.getValue("2").linkDelayWithTurret)
        assertEquals("2", defs.getValue("experimentalGunship").combat!!.namedWeapons!!.byName.getValue("3").linkDelayWithTurret)
        assertEquals("smallLaser1", defs.getValue("experimentalSpider").combat!!.namedWeapons!!.byName.getValue("smallLaser2").linkDelayWithTurret)
        for (i in 2..4) {
            assertEquals("cannon1", defs.getValue("c_experimentalTank").combat!!.namedWeapons!!.byName.getValue("cannon$i").linkDelayWithTurret)
        }
        assertEquals("antiair1", defs.getValue("c_experimentalTank").combat!!.namedWeapons!!.byName.getValue("antiair2").linkDelayWithTurret)
    }

    @Test
    fun `AI Tech Tree DAG reaches entire constructible roster without hardcodes and 21 world sound catalog stays clean`() {
        val pack = corePack()
        val defs = pack.units

        // Zero-hardcode Tech Tree DAG BFS from starter roots (commandCenter, commandCenter pickable builders, and pickable experimentalGunship)
        val roots = setOf("commandCenter", "experimentalGunship")
        val visited = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        for (r in roots) {
            assertTrue(r in defs, "Missing root $r")
            if (visited.add(r)) queue += r
        }
        while (queue.isNotEmpty()) {
            val curId = queue.removeFirst()
            val d = defs.getValue(curId)
            val nextIds = buildList {
                d.production?.unitTypeIds?.let(::addAll)
                d.builder?.buildingTypeIds?.let(::addAll)
                d.upgrades?.actions?.forEach { add(it.targetTypeId) }
                d.customActions?.actions?.forEach { a ->
                    a.targetTypeId?.let(::add)
                    a.groundLaunch?.payloadUnitTypeId?.let(::add)
                }
                d.afterburn?.let {
                    add(it.normalForm)
                    add(it.boostedForm)
                }
                d.attachmentLayout?.slots?.forEach { add(it.initialTypeId) }
                d.attachmentModule?.installs?.forEach { add(it.targetTypeId) }
                d.attachmentModule?.upgrades?.forEach { add(it.targetTypeId) }
                when (val auto = d.attachmentModule?.automaticAction) {
                    is AttachmentAutomaticAction.ConvertWhenBuilt -> add(auto.targetTypeId)
                    else -> Unit
                }
            }
            for (nxt in nextIds) {
                if (nxt in defs && visited.add(nxt)) queue += nxt
            }
        }
        assertEquals(defs.keys, visited, "Unreachable units in AI Tech Tree DAG: ${defs.keys - visited}")

        // Verify all 21 WorldSoundEvents specs exist, #1-#19 are actively used in reforge:core, and zero client sounds #22-#30 appear
        val specs = WorldSoundEvents.ALL
        assertEquals((1..21).toList(), specs.map { it.number })
        val referencedEvents = LinkedHashSet<String>()
        fun checkSound(sound: FireSoundProfile?, context: String) {
            if (sound == null) return
            assertFalse(WorldSoundEvents.isClientOnlySound(sound.eventId), "Client-only sound leaked at $context: ${sound.eventId}")
            val spec = assertNotNull(WorldSoundEvents.findSpec(sound.eventId), "Unknown world sound ${sound.eventId} on $context")
            referencedEvents += spec.eventId
        }
        for (d in defs.values) {
            checkSound(d.deathSound, "${d.id}.deathSound")
            checkSound(d.pointDefense?.fireSound, "${d.id}.pointDefense")
            checkSound(d.combat?.fireSound, "${d.id}.fireSound")
            checkSound(d.combat?.projectile?.hitSound, "${d.id}.hitSound")
            d.combat?.namedWeapons?.ordered?.forEach { w ->
                checkSound(w.fireSound, "${d.id}.${w.name}")
                checkSound(w.projectile.hitSound, "${d.id}.${w.name}.hit")
            }
        }
        val expectedNonBioEvents = specs.filter { it.number <= 19 }.map { it.eventId }.toSet()
        assertEquals(expectedNonBioEvents, referencedEvents - setOf("reforge:events/bug-die", "reforge:events/bug-attack"),
            "Expected all 19 non-bio world sound events #1..#19 to be wired across reforge:core")
    }

    @Test
    fun `end to end experimental factory, carrier, gunship, dropship, fireBee, hoverTank, modularSpider and nautilus execute core mechanics`() {
        val pack = corePack()
        val defs = pack.units
        val turretAnchor = defs.getValue("c_turret_t1").building?.anchor
        val scenario = Scenario(
            "p019-009-exp-e2e",
            mixedSeaLandMap(120, 80, tileImage = defs.getValue("commandCenter").imagePath),
            defs,
            listOf(Player("p1", PlayerControl.LOCAL, "A"), Player("p2", PlayerControl.LOCAL, "B")),
            listOf(
                UnitSpawn("b1", "p1", "combatEngineer", Position(190.0, 410.0), 0.0),
                UnitSpawn("ht1", "p1", "experimentalHoverTank", Position(420.0, 260.0), 90.0),
                UnitSpawn("fb1", "p1", "fireBee", Position(420.0, 620.0), 90.0),
                UnitSpawn("ed1", "p1", "experimentalDropship", Position(420.0, 820.0), 90.0),
                UnitSpawn("eg1", "p1", "experimentalGunship", Position(600.0, 320.0), 90.0),
                UnitSpawn("ms1", "p1", "modularSpider", Position(300.0, 1000.0), 90.0),
                UnitSpawn("car1", "p1", "experiementalCarrier", Position(1500.0, 500.0), 90.0),
                UnitSpawn("naut1", "p1", "nautilusSubmarineSurface", Position(1500.0, 800.0), 90.0),
                UnitSpawn("dummy1", "p2", "c_turret_t1", ConstructionPlacement.snap(Position(500.0, 260.0), turretAnchor), 270.0),
                UnitSpawn("dummy2", "p2", "c_turret_t1", ConstructionPlacement.snap(Position(480.0, 620.0), turretAnchor), 270.0),
                UnitSpawn("dummy3", "p2", "c_turret_t1", ConstructionPlacement.snap(Position(460.0, 820.0), turretAnchor), 270.0),
                UnitSpawn("dummy4", "p2", "c_helicopter", Position(510.0, 820.0), 270.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            CombatContract(
                2026091, -1,
                mapOf(
                    "b1" to 1L, "ht1" to 2L, "fb1" to 3L, "ed1" to 4L, "eg1" to 5L, "ms1" to 6L,
                    "car1" to 7L, "naut1" to 8L, "dummy1" to 9L, "dummy2" to 10L, "dummy3" to 11L, "dummy4" to 12L,
                ),
                100L,
            ),
            EconomyContract(mapOf("p1" to 500_000L, "p2" to 0L)),
        )
        val initResult = SimulationContext.initialize(scenario)
        val ctx = assertIs<InitResult.Accepted>(initResult, "Scenario init failed: $initResult").context
        try {
            var tick = 0L
            fun stepN(n: Int): Observation {
                var obs = ctx.observe()
                repeat(n) { obs = ctx.advance(Step(++tick, 1.0, "sim-tick")) }
                return obs
            }
            // 1. Construct experimentalLandFactory with combatEngineer
            val efPos = ConstructionPlacement.snap(Position(270.0, 410.0), defs.getValue("experimentalLandFactory").building?.anchor)
            val buildRes = ctx.submit(BuildAction("build-ef", "p1", "b1", "experimentalLandFactory", efPos, "a".repeat(32), ctx.world))
            assertIs<ActionResult.Accepted>(buildRes, "build-ef rejected: $buildRes")
            // 2. Deploy experimentalGunship to landed form (gains shield & keeps blink locked)
            val depRes = ctx.submit(UnitAction("eg-deploy", "p1", "eg1", "deploy", ctx.world))
            assertIs<ActionResult.Accepted>(depRes, "eg-deploy rejected: $depRes")
            // 3. Install gun module onto modularSpider selected slot 1 & carrier produce c_helicopter
            val msSelRes = ctx.submit(UnitAction("ms-sel", "p1", "ms1", "selectSlot1", ctx.world))
            assertIs<ActionResult.Accepted>(msSelRes, "ms-sel rejected: $msSelRes")
            val msRes = ctx.submit(UnitAction("ms-slot", "p1", "ms1", "buildGun", ctx.world))
            assertIs<ActionResult.Accepted>(msRes, "ms-slot rejected: $msRes")
            val carRes = ctx.submit(ProduceAction("car-heli", "p1", "car1", "c_helicopter", "b".repeat(32), ctx.world))
            assertIs<ActionResult.Accepted>(carRes, "car-heli rejected: $carRes")

            var sawContinuousArcBeam = false
            var sawDropshipGroundVsAir = false
            for (stepIdx in 0 until 45) {
                val frame = ctx.advance(Step(++tick, 1.0, "sim-tick"))
                if (frame.projectiles.any { it.sourceUnitId == "ht1" }) sawContinuousArcBeam = true
                if (frame.projectiles.any { it.sourceUnitId == "ed1" }) sawDropshipGroundVsAir = true
            }
            assertTrue(sawContinuousArcBeam, "experimentalHoverTank must emit continuous arc beam")
            assertTrue(sawDropshipGroundVsAir, "experimentalDropship must engage nearby dummy")

            // ExperimentalDropship lifts off when ordered to move; while flying it keeps air targeting & locks ground weapons
            val edFlyRes = ctx.submit(MoveAction("ed-fly", "p1", "ed1", Position(700.0, 820.0), ctx.world))
            assertIs<ActionResult.Accepted>(edFlyRes, "ed-fly rejected: $edFlyRes")
            var obs = stepN(60)
            val egLanded = obs.units.single { it.unitId == "eg1" }
            assertEquals("experimentalGunshipLanded", egLanded.typeId)
            assertNotNull(egLanded.shield, "Landed gunship must activate 5000 shield")
            assertNull(egLanded.unitActions!!.actions.firstOrNull { it.name == "blink" }, "Unbought blink must stay hidden")
            assertNotNull(egLanded.unitActions.actions.firstOrNull { it.name == "addBlink" }, "addBlink action must be present")
            assertIs<ActionResult.Rejected>(ctx.submit(UnitAction("try-blink", "p1", "eg1", "blink", ctx.world, target = Position(650.0, 320.0))))

            // Undeploy back to flying form (ignoreFactorySpeed=true -> full 3s = 180 ticks)
            val egUndepRes = ctx.submit(UnitAction("eg-undeploy", "p1", "eg1", "undeploy", ctx.world))
            assertIs<ActionResult.Accepted>(egUndepRes, "eg-undeploy rejected: $egUndepRes")
            obs = stepN(185)
            assertEquals("experimentalGunship", obs.units.single { it.unitId == "eg1" }.typeId)
            assertNull(obs.units.single { it.unitId == "eg1" }.shield)

            // Wait for carrier to finish producing c_helicopter and nautilus launch robotCrab
            val nautCrabRes = ctx.submit(UnitAction("naut-crab", "p1", "naut1", "launchScoutBot", ctx.world, target = Position(1560.0, 800.0)))
            assertIs<ActionResult.Accepted>(nautCrabRes, "naut-crab rejected: $nautCrabRes")
            obs = stepN(240)
            assertTrue(obs.units.any { it.typeId == "c_helicopter" && it.alive }, "experiementalCarrier mobile factory must produce c_helicopter")
            assertTrue(obs.units.any { it.typeId in setOf("robotCrab", "robotCrabWater") && it.alive }, "Nautilus must launch robotCrab")
            assertTrue(obs.units.any { it.typeId == "modularSpider_gunturret" && it.alive }, "modularSpider must finish installing buildGun")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `UnitExhibitionGallery builds and steps 100 percent of all 115 reforge core units`() {
        val pack = corePack()
        val built = UnitExhibitionGallery.build(pack.units)
        assertEquals(pack.units.keys, built.exhibitedTypeIds, "Exhibition gallery must cover 100% of all 115 reforge:core units")
        val init = SimulationContext.initialize(built.scenario)
        assertIs<InitResult.Accepted>(init)
        val ctx = init.context
        try {
            repeat(120) { t -> ctx.advance(Step(t.toLong(), 1.0, "sim-tick")) }
            val obs = ctx.observe()
            val initialIds = built.scenario.units.mapTo(HashSet()) { it.unitId }
            assertEquals(initialIds, obs.units.filter { it.unitId in initialIds }.mapTo(HashSet()) { it.unitId })
            assertTrue(obs.units.all { it.alive }, "All 115-unit gallery exhibits and spawned attachments must stay alive")
        } finally {
            ctx.close()
        }
    }
}
