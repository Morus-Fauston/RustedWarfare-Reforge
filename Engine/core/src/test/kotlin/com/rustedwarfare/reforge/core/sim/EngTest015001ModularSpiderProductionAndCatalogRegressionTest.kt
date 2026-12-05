package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngTest015001ModularSpiderProductionAndCatalogRegressionTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(16.0, 4.0)

    private fun coreUnits(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun openLandMap(width: Int = 50, height: Int = 50): MapDefinition {
        val open = BlockingGrid(width, height, BooleanArray(width * height))
        val waterBlocked = BlockingGrid(width, height, BooleanArray(width * height) { true })
        return MapDefinition(
            widthTiles = width,
            heightTiles = height,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(width * height),
            blocking = open,
            waterBlockingOverride = waterBlocked,
            hoverBlockingOverride = open,
            overCliffBlockingOverride = open,
            overCliffWaterBlockingOverride = open,
        )
    }

    private fun openWaterMap(width: Int = 50, height: Int = 50): MapDefinition {
        val cells = BooleanArray(width * height) { true }
        val passableWater = BooleanArray(width * height) { false }
        return MapDefinition(
            widthTiles = width,
            heightTiles = height,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(width * height),
            blocking = BlockingGrid(width, height, cells),
            waterBlockingOverride = BlockingGrid(width, height, passableWater),
            hoverBlockingOverride = BlockingGrid(width, height, passableWater),
            overCliffBlockingOverride = BlockingGrid(width, height, cells),
            overCliffWaterBlockingOverride = BlockingGrid(width, height, passableWater),
            waterCellsOverride = BooleanArray(width * height) { true },
            nativeLiquidCellsOverride = BooleanArray(width * height) { true },
        )
    }

    private fun buildScenario(
        id: String,
        units: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        water: Boolean = false,
        credits: Long = 500_000L,
    ): Scenario = Scenario(
        scenarioId = id,
        map = if (water) openWaterMap() else openLandMap(),
        players = listOf(Player("p1", PlayerControl.LOCAL, "team-a"), Player("p2", PlayerControl.LOCAL, "team-b")),
        unitDefinitions = units,
        units = spawns,
        coordinateModel = coordModel,
        timeModel = timeModel,
        movementContract = moveContract,
        combatContract = CombatContract(
            12345,
            -1,
            spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
            (spawns.size + 100).toLong(),
        ),
        economyContract = EconomyContract(mapOf("p1" to credits, "p2" to credits)),
    )

    @Test
    fun all_producible_core_catalog_units_produce_exit_and_move_240_steps_without_crashing() {
        val units = coreUnits()
        val produciblePairs = mutableListOf<Pair<String, String>>()
        for ((producerId, producerDef) in units.entries.sortedBy { it.key }) {
            val prod = producerDef.production ?: continue
            for (productId in prod.unitTypeIds) {
                produciblePairs += producerId to productId
            }
        }
        val uniqueProducts = produciblePairs.map { it.second }.toSet()
        assertTrue(
            produciblePairs.size >= 76,
            "Expected >= 76 (producer, product) entries in reforge:core, found ${produciblePairs.size} (unique=${uniqueProducts.size})",
        )
        assertTrue("modularSpider" in uniqueProducts, "Expected modularSpider in producible catalog")

        val producedSuccess = mutableListOf<Pair<String, String>>()
        var nonceCounter = 1
        for ((producerId, productId) in produciblePairs) {
            val producerDef = units.getValue(producerId)
            val productDef = units.getValue(productId)
            val useWater = producerDef.foundationMovementType == MovementType.WATER ||
                producerDef.movement.type == MovementType.WATER ||
                productDef.movement.type == MovementType.WATER
            val spawnPos = Position(420.0, 360.0)
            val scenario = buildScenario(
                id = "catalog-prod-$producerId-$productId",
                units = units,
                spawns = listOf(UnitSpawn("producer", "p1", producerId, spawnPos, 90.0)),
                water = useWater,
            )
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(scenario),
                "Init failed for producer=$producerId product=$productId",
            ).context
            try {
                val nonce = (nonceCounter++).toString(16).padStart(32, '0')
                val req = ctx.submit(ProduceAction("produce-$producerId-$productId", "p1", "producer", productId, nonce, ctx.world))
                assertIs<ActionResult.Accepted>(req, "Produce rejected for producer=$producerId product=$productId: $req")

                var step = 0L
                var bornUnit: UnitObservation? = null
                val maxSteps = 12_000L
                while (step < maxSteps) {
                    val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                    val found = obs.units.firstOrNull { it.ownerPlayerId == "p1" && it.typeId == productId && it.unitId != "producer" }
                    if (found != null) {
                        bornUnit = found
                        break
                    }
                }
                val spawned = assertNotNull(
                    bornUnit,
                    "Unit $productId from $producerId did not complete production within $maxSteps steps",
                )
                assertTrue(spawned.alive, "Produced $productId from $producerId should be alive")

                // Issue a move order if the unit is mobile and not carried inside its producer
                if (productDef.movement.type != MovementType.NONE && spawned.carriedBy == null) {
                    val moveTarget = Position(680.0, 560.0)
                    val moveRes = ctx.submit(MoveAction("move-$productId", "p1", spawned.unitId, moveTarget, ctx.world))
                    assertIs<ActionResult.Accepted>(moveRes, "MoveAction rejected for $productId: $moveRes")
                }
                repeat(240) {
                    ctx.advance(Step(step++, 1.0, "sim-tick"))
                }
                val after = ctx.observe().units.firstOrNull { it.unitId == spawned.unitId }
                assertNotNull(after, "Produced $productId from $producerId disappeared during 240-step run")
                assertTrue(after.alive, "Produced $productId from $producerId died unexpectedly during 240-step run")
                producedSuccess += producerId to productId
            } finally {
                ctx.close()
            }
        }
        assertEquals(produciblePairs.size, producedSuccess.size)
    }

    @Test
    fun experimental_land_factory_produced_modular_spider_initializes_six_slots_ground_height_and_installs_weapon_module() {
        val units = coreUnits()
        val scenario = buildScenario(
            id = "exp-factory-modular-spider",
            units = units,
            spawns = listOf(UnitSpawn("expFac", "p1", "experimentalLandFactory", Position(420.0, 320.0), 90.0)),
            water = false,
            credits = 100_000L,
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val nonce = "a".repeat(32)
            assertIs<ActionResult.Accepted>(
                ctx.submit(ProduceAction("prod-spider", "p1", "expFac", "modularSpider", nonce, ctx.world)),
            )
            var step = 0L
            var spider: UnitObservation? = null
            while (step < 12_000L) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                val candidate = obs.units.firstOrNull { it.typeId == "modularSpider" }
                if (candidate != null) {
                    spider = candidate
                    break
                }
            }
            val born = assertNotNull(spider, "experimentalLandFactory must produce modularSpider without crashing")
            assertEquals(0.0, born.height, 1e-6, "Factory-produced modularSpider must spawn on ground with zero drop height")
            val overview = assertNotNull(born.attachmentOverview, "Produced modularSpider must have attachmentOverview")
            assertEquals(6, overview.slots.size)
            assertEquals((1..6).toList(), overview.slots.map { it.number })
            assertTrue(overview.slots.all { it.typeId == "modularSpider_emptySlot" })
            assertEquals(6, overview.slots.map { it.unitId }.toSet().size)

            // Verify ground height stays 0 (no spurious openingFallSpeed bounce) and unit can move
            repeat(15) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
            val settled = ctx.observe().units.single { it.unitId == born.unitId }
            assertEquals(0.0, settled.height, 1e-6)
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("move-spider", "p1", born.unitId, Position(660.0, 480.0), ctx.world)),
            )
            repeat(120) { ctx.advance(Step(step++, 1.0, "sim-tick")) }

            // Select slot 1 and install a weapon module
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("sel-1", "p1", born.unitId, "selectSlot1", ctx.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("buy-gun", "p1", born.unitId, "buildGun", ctx.world)),
            )
            repeat(1200) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
            val updated = ctx.observe().units.single { it.unitId == born.unitId }
            val slot1 = assertNotNull(updated.attachmentOverview).slots.single { it.number == 1 }
            assertEquals("modularSpider_gunturret", slot1.typeId)
            assertEquals(1f, slot1.progress)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun sandbox_spawn_initializes_modular_spider_attachments_rejects_bare_module_and_rolls_back_failed_batch() {
        val units = coreUnits()
        val scenario = buildScenario(
            id = "sandbox-spawn-modular-spider",
            units = units,
            spawns = listOf(UnitSpawn("cc", "p1", "commandCenter", Position(200.0, 200.0), 90.0)),
            water = false,
            credits = 50_000L,
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            var step = 0L
            // 1. Bare attachment modules MUST be rejected cleanly without crashing
            val (obsAfterReject, rejectReceipts) = ctx.advanceSandbox(
                Step(step++, 1.0, "sim-tick"),
                listOf(
                    SandboxCommandRequest(1L, ctx.world, 1L, "/spawn modularSpider_emptySlot") to
                        SandboxCommand.Spawn("modularSpider_emptySlot", Position(420.0, 320.0), "p1", 90.0),
                    SandboxCommandRequest(2L, ctx.world, 1L, "/spawn modularSpider_gunturret") to
                        SandboxCommand.Spawn("modularSpider_gunturret", Position(460.0, 320.0), "p1", 90.0),
                ),
            )
            assertEquals(2, rejectReceipts.size)
            assertTrue(rejectReceipts.all { it.status == SandboxCommandStatus.REJECTED && it.code == "opening-only-type" })
            assertTrue(obsAfterReject.units.none { it.typeId == "modularSpider_emptySlot" || it.typeId == "modularSpider_gunturret" })

            // 2. Atomic batch rollback when entry 0 spawns modularSpider and entry 1 is invalid bare module
            val failingBatch = SandboxCommand.SpawnBatch(
                listOf(
                    SandboxCommand.Deployment("spider", SandboxCommand.Spawn("modularSpider", Position(420.0, 320.0), "p1", 90.0)),
                    SandboxCommand.Deployment("bad", SandboxCommand.Spawn("modularSpider_emptySlot", Position(460.0, 320.0), "p1", 90.0)),
                ),
            )
            val (obsAfterBatchReject, batchReceipts) = ctx.advanceSandbox(
                Step(step++, 1.0, "sim-tick"),
                listOf(SandboxCommandRequest(3L, ctx.world, 1L, failingBatch) to failingBatch),
            )
            assertEquals(SandboxCommandStatus.REJECTED, batchReceipts.single().status)
            assertTrue(obsAfterBatchReject.units.none { it.typeId == "modularSpider" || it.typeId == "modularSpider_emptySlot" })
            // Verify subsequent step stays clean (no leaked attachedUnitIds)
            ctx.advance(Step(step++, 1.0, "sim-tick"))

            // 3. Valid /spawn modularSpider succeeds with 6 initialized slots and zero ground height
            val (obsAfterSpawn, spawnReceipts) = ctx.advanceSandbox(
                Step(step++, 1.0, "sim-tick"),
                listOf(
                    SandboxCommandRequest(4L, ctx.world, 1L, "/spawn modularSpider") to
                        SandboxCommand.Spawn("modularSpider", Position(420.0, 320.0), "p1", 90.0),
                ),
            )
            val applied = spawnReceipts.single()
            assertEquals(SandboxCommandStatus.APPLIED, applied.status, "Expected modularSpider sandbox spawn applied: $applied")
            val spawnedSpider = obsAfterSpawn.units.single { it.unitId == applied.unitId }
            assertEquals(0.0, spawnedSpider.height, 1e-6)
            val overview = assertNotNull(spawnedSpider.attachmentOverview)
            assertEquals(6, overview.slots.size)
            assertTrue(overview.slots.all { it.typeId == "modularSpider_emptySlot" })

            // Install weapon module on sandbox-spawned spider to prove full attachment lifecycle works
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("sb-sel-2", "p1", spawnedSpider.unitId, "selectSlot2", ctx.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("sb-gun-2", "p1", spawnedSpider.unitId, "buildGun", ctx.world)),
            )
            repeat(60) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
            val slot2 = assertNotNull(ctx.observe().units.single { it.unitId == spawnedSpider.unitId }.attachmentOverview)
                .slots.single { it.number == 2 }
            assertEquals("modularSpider_gunturret", slot2.typeId)
            assertFalse(ctx.observe().units.none { it.unitId == slot2.unitId })
        } finally {
            ctx.close()
        }
    }
}
