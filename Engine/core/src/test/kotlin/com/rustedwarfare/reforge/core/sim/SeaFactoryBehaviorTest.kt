package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.*
import java.nio.file.Path
import kotlin.test.*

class SeaFactoryBehaviorTest {
    // Merged from SeaFactoryBirthBoundaryTest
    @Test fun native_speed_thresholds_use_strict_float_comparisons_for_the_birth_protection_timer() = WaterTestScene.withMap { map ->
        for ((speed, timer) in listOf(.75 to 30f, .749 to 60f, .55 to 60f, .549 to 80f)) {
            val base = SeaFactoryScene.scenario(map, tier = "seaFactoryT2")
            val source = base.unitDefinitions.getValue("heavyBattleship")
            // Finite speed instrument; the loaded factory, build metadata, hull and real birth path are retained.
            val product = UnitDefinition(source.id, source.className, source.radius, source.displayRadius, source.totalFrames,
                source.imagePath, source.imageScale, source.movement.copy(moveSpeed = speed), source.retainedUnconsumed,
                source.fogOfWarSightRange, combat = source.combat, build = source.build)
            val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(base.copy(
                unitDefinitions = base.unitDefinitions + ("heavyBattleship" to product)))).context
            try {
                assertIs<ActionResult.Accepted>(context.submit(ProduceAction("pay", "p1", "factory", "heavyBattleship", "a".repeat(32), context.world)))
                var q = 0L
                while (context.observe().production!!.units.isEmpty() && q < 2600L) context.advance(Step(q++, 1.0, "sim-tick"))
                assertEquals(timer, context.observe().production!!.units.single().birthRemaining, "speed=$speed")
                assertEquals(Position(510.0, 170.0), context.observe().units.single { it.typeId == "heavyBattleship" }.position)
                assertEquals(5000L, context.observePlayer(context.world, "p1").balance)
            } finally { context.close() }
        }
    }

    @Test fun an_outside_birth_rolls_back_the_frame_and_cancelling_the_paid_item_allows_same_step_recovery() = WaterTestScene.withMap { map ->
        // A trusted-host preplaced n-footprint fits, but the r40 birth circle would extend beyond the map.
        // Ordinary player construction uses the larger o-footprint and cannot place this site.
        val base = SeaFactoryScene.scenario(map, tier = "seaFactoryT2")
        val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(base.copy(
            units = base.units.map { it.copy(position = Position(510.0, 350.0)) }))).context
        try {
            assertIs<ActionResult.Accepted>(context.submit(ProduceAction("pay", "p1", "factory", "heavyBattleship", "a".repeat(32), context.world)))
            var q = 0L
            var before: Observation? = null
            var failure: IllegalArgumentException? = null
            while (q < 2600L) {
                val previous = context.observe()
                try { context.advance(Step(q, 1.0, "sim-tick")); q++ }
                catch (error: IllegalArgumentException) { before = previous; failure = error; break }
            }
            assertTrue(assertNotNull(failure).message.orEmpty().contains("Produced unit collision circle"))
            val old = assertNotNull(before)
            assertSame(old, context.observe())
            assertEquals(5000L, context.observePlayer(context.world, "p1").balance)
            assertEquals(1, old.economy!!.queuedProduction.getValue("factory").size)
            assertEquals(0L, old.production!!.lastBirthSerial)
            assertTrue(old.units.none { it.unitId.startsWith("produced:") })
            assertIs<ActionResult.Accepted>(context.submit(CancelProductionAction("cancel", "p1", "factory", "heavyBattleship", context.world)))
            assertEquals(11000L, context.observePlayer(context.world, "p1").balance)
            assertEquals("duplicate-unit-nonce", assertIs<ActionResult.Rejected>(context.submit(
                ProduceAction("used", "p1", "factory", "heavyBattleship", "a".repeat(32), context.world))).error.code)
            val recovered = context.advance(Step(q, 1.0, "sim-tick"))
            assertEquals(old.combat!!.nextObjectId, recovered.combat!!.nextObjectId)
            assertEquals(0L, recovered.production!!.lastBirthSerial)
            assertTrue(recovered.economy!!.queuedProduction.getValue("factory").isEmpty())
            assertEquals(1, old.economy.queuedProduction.getValue("factory").size)
        } finally { context.close() }
    }

    @Test fun an_external_dry_wall_blocks_the_native_exit_without_duplicate_birth_or_charge_and_a_legal_move_recovers() = WaterTestScene.withMap { source ->
        val gids = source.groundGids
        for (column in 20..39) gids[15 * 40 + column] = 1
        val map = MapDefinition(40, 20, 20, 20, source.tileSets, gids,
            BlockingGrid(40, 20, BooleanArray(800) { gids[it] == 2 }))
        val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(SeaFactoryScene.scenario(map, tier = "seaFactoryT2"))).context
        try {
            val id = "produced:p1:${"b".repeat(32)}"
            assertIs<ActionResult.Accepted>(context.submit(ProduceAction("pay", "p1", "factory", "heavyBattleship", "b".repeat(32), context.world)))
            var q = 0L
            val events = mutableListOf<Event>()
            fun tick() = context.advance(Step(q++, 1.0, "sim-tick")).also { events += it.events }
            while (context.observe().units.none { it.unitId == id } && q < 2600L) tick()
            repeat(450) { tick() }
            val blocked = context.observe()
            assertEquals(1, events.count { it.kind == "unit-produced" && it.unitId == id })
            assertTrue(events.any { it.kind == "movement-blocked" && it.unitId == id })
            assertTrue(events.none { it.kind == "path-unreachable" && it.unitId == id })
            assertEquals(Position(509.0, 285.0), blocked.units.single { it.unitId == id }.moveTarget)
            assertTrue(blocked.units.single { it.unitId == id }.position.y + 40.0 <= 300.0 + 1e-9)
            assertEquals(0f, blocked.production!!.units.single().birthRemaining)
            assertEquals(5000L, context.observePlayer(context.world, "p1").balance)
            val recovery = assertIs<ActionResult.Accepted>(context.submit(MoveAction("recover", "p1", id, Position(610.0, 250.0), context.world)))
            repeat(400) { tick() }
            val start = blocked.units.single { it.unitId == id }
            val end = context.observe().units.single { it.unitId == id }
            assertTrue(end.position.x > 590.0,
                "Recovery kept ship at ${end.position}/${end.heading} from ${start.position}/${start.heading}, events=${recovery.events}")
            assertEquals(1, context.observe().production!!.units.size)
            assertEquals(5000L, context.observePlayer(context.world, "p1").balance)
        } finally { context.close() }
    }

    // Merged from SeaFactoryFailureTest
    private fun scene(map: MapDefinition, tier: String, money: Long, enemy: Boolean = false): Scenario {
        val base = SeaFactoryScene.scenario(map, tier = tier)
        val spawns = base.units + if (enemy) listOf(UnitSpawn("enemy", "p2", "heavyBattleship", Position(650.0, 150.0), 270.0)) else emptyList()
        return base.copy(players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)), units = spawns,
            combatContract = CombatContract(12345, -1, spawns.mapIndexed { i, spawn -> spawn.unitId to i + 8L }.toMap(), spawns.size + 8L),
            economyContract = EconomyContract(mapOf("p1" to money, "p2" to 0L)))
    }

    @Test fun insufficient_money_and_last_item_cancellation_preserve_the_typed_queue_nonce_and_owner_boundaries() = WaterTestScene.withMap { map ->
        for ((tier, cost) in listOf("seaFactory" to 2000L, "seaFactoryT2" to 6000L)) {
            val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene(map, tier, cost - 1))).context
            try {
                val result = if (tier == "seaFactory") context.submit(UpgradeAction("poor", "p1", "factory", "upgrade_t2", context.world))
                    else context.submit(ProduceAction("poor", "p1", "factory", "heavyBattleship", "a".repeat(32), context.world))
                assertEquals("insufficient-funds", assertIs<ActionResult.Rejected>(result).error.code)
                assertEquals(cost - 1, context.observePlayer(context.world, "p1").balance)
                assertTrue(context.observe().economy!!.queuedProduction.getValue("factory").isEmpty())
                assertTrue(context.observe().upgrades?.queues?.get("factory").orEmpty().isEmpty())
            } finally { context.close() }
        }
        val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene(map, "seaFactoryT2", 12000L))).context
        try {
            val other = context.observePlayer(context.world, "p2")
            for (nonce in listOf("a", "b")) assertIs<ActionResult.Accepted>(context.submit(
                ProduceAction("pay-$nonce", "p1", "factory", "heavyBattleship", nonce.repeat(32), context.world)))
            val paid = context.advance(Step(0, 1.0, "sim-tick"))
            assertEquals(0L, context.observePlayer(context.world, "p1").balance)
            assertEquals("not-owner", assertIs<ActionResult.Rejected>(context.submit(
                ProduceAction("foreign", "p2", "factory", "wrong", "bad", context.world))).error.code)
            assertTrue(context.observePlayer(context.world, "p2").factoryQueues.isEmpty())
            assertEquals(other.balance, context.observePlayer(context.world, "p2").balance)
            assertIs<ActionResult.Accepted>(context.submit(CancelProductionAction("cancel-last", "p1", "factory", "heavyBattleship", context.world)))
            val kept = context.observe().economy!!.queuedProduction.getValue("factory")
            assertEquals(listOf("a".repeat(32)), kept.map { it.unitNonce })
            assertEquals(paid.economy!!.queuedProduction.getValue("factory").first(), kept.single())
            assertEquals(6000L, context.observePlayer(context.world, "p1").balance)
            assertEquals("duplicate-unit-nonce", assertIs<ActionResult.Rejected>(context.submit(
                ProduceAction("duplicate", "p1", "factory", "heavyBattleship", "a".repeat(32), context.world))).error.code)
            assertIs<ActionResult.Accepted>(context.submit(CancelProductionAction("cancel-first", "p1", "factory", "heavyBattleship", context.world)))
            assertEquals(12000L, context.observePlayer(context.world, "p1").balance)
            assertEquals("empty-production-queue", assertIs<ActionResult.Rejected>(context.submit(
                CancelProductionAction("empty", "p1", "factory", "heavyBattleship", context.world))).error.code)
            assertEquals(2, paid.economy.queuedProduction.getValue("factory").size)
            assertEquals(0L, paid.economy.balances.getValue("p1"))
        } finally { context.close() }
    }

    @Test fun real_shell_death_refunds_the_pending_sea_upgrade_or_both_products_once_and_never_completes_them() = WaterTestScene.withMap { map ->
        for (tier in listOf("seaFactory", "seaFactoryT2")) {
            val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene(map, tier, 18000L, enemy = true))).context
            try {
                if (tier == "seaFactory") assertIs<ActionResult.Accepted>(context.submit(
                    UpgradeAction("upgrade", "p1", "factory", "upgrade_t2", context.world)))
                else for (nonce in listOf("a", "b")) assertIs<ActionResult.Accepted>(context.submit(
                    ProduceAction("product-$nonce", "p1", "factory", "heavyBattleship", nonce.repeat(32), context.world)))
                val paid = context.observe()
                var q = 0L
                while (context.observe().units.single { it.unitId == "factory" }.alive && q < 1200L)
                    context.advance(Step(q++, 1.0, "sim-tick"))
                val death = context.observe()
                assertFalse(death.units.single { it.unitId == "factory" }.alive)
                assertEquals(tier, death.units.single { it.unitId == "factory" }.typeId)
                assertEquals(18000L, context.observePlayer(context.world, "p1").balance)
                val refund = if (tier == "seaFactory") "upgrade-refunded" else "production-refunded"
                assertEquals(1, death.events.count { it.kind == refund && it.unitId == "factory" })
                assertTrue(death.economy!!.queuedProduction.getValue("factory").isEmpty())
                assertTrue(death.upgrades?.queues?.get("factory").orEmpty().isEmpty())
                assertTrue(death.units.none { it.unitId.startsWith("produced:") })
                val later = if (tier == "seaFactory") context.submit(UpgradeAction("later", "p1", "factory", "upgrade_t2", context.world))
                    else context.submit(ProduceAction("later", "p1", "factory", "heavyBattleship", "c".repeat(32), context.world))
                assertEquals("inactive-unit", assertIs<ActionResult.Rejected>(later).error.code)
                repeat(2700) {
                    val frame = context.advance(Step(q++, 1.0, "sim-tick"))
                    assertTrue(frame.events.none { it.kind == refund && it.unitId == "factory" })
                }
                assertEquals(18000L, context.observePlayer(context.world, "p1").balance)
                assertEquals(if (tier == "seaFactory") 16000L else 6000L, paid.economy!!.balances.getValue("p1"))
                assertTrue(context.observe().units.none { it.unitId.startsWith("produced:") })
            } finally { context.close() }
        }
    }

    // Merged from SeaFactoryProductionTest
    @Test fun the_paid_water_hull_is_born_at_the_native_clamp_with_sixty_frame_protection_and_leaves_the_factory() = WaterTestScene.withMap { map ->
        for (format in listOf("ini", "json", "hjson")) {
            val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(SeaFactoryScene.scenario(map, format, "seaFactoryT2"))).context
            try {
                val id = "produced:p1:${"b".repeat(32)}"
                assertIs<ActionResult.Accepted>(context.submit(ProduceAction("ship", "p1", "factory", "heavyBattleship", "b".repeat(32), context.world)))
                var q = 0L
                while (context.observe().units.none { it.unitId == id } && q < 2600L)
                    context.advance(Step(q++, 1.0, "sim-tick"))
                val birth = context.observe()
                val ship = birth.units.single { it.unitId == id }
                assertEquals(Position(510.0, 170.0), ship.position)
                assertEquals(Position(509.0, 285.0), ship.moveTarget)
                assertEquals(180.0, ship.heading)
                assertEquals(60f, birth.production!!.units.single { it.unitId == id }.birthRemaining)
                assertNull(ship.mechPose)
                repeat(59) { context.advance(Step(q++, 1.0, "sim-tick")) }
                assertEquals(1f, context.observe().production!!.units.single { it.unitId == id }.birthRemaining)
                repeat(350) { context.advance(Step(q++, 1.0, "sim-tick")) }
                assertEquals(0f, context.observe().production!!.units.single { it.unitId == id }.birthRemaining)
                assertTrue(context.observe().units.single { it.unitId == id }.position.y > 270.0, format)
                assertEquals(5000L, context.observePlayer(context.world, "p1").balance)
            } finally { context.close() }
        }
    }

    // Merged from SeaFactoryUpgradeTest
    @Test fun a_wounded_sea_factory_keeps_exact_health_when_its_native_tier_change_does_not_write_health() = WaterTestScene.withMap { map ->
        val original = CombatTestContent.scenario().unitDefinitions.getValue("c_tank")
        // Explicit trusted-host damage/cooldown control; the hit still uses the real public combat lifecycle.
        val shooter = UnitDefinition(original.id, original.className, original.radius, original.displayRadius,
            original.totalFrames, original.imagePath, original.imageScale, original.movement,
            original.retainedUnconsumed, original.fogOfWarSightRange, original.combat!!.let {
                it.copy(shootDelay = 100000.0, projectile = it.projectile.copy(directDamage = 493.0)) })
        val base = SeaFactoryScene.scenario(map)
        val input = base.copy(unitDefinitions = base.unitDefinitions + ("c_tank" to shooter),
            units = listOf(UnitSpawn("factory", "p1", "seaFactory", Position(450.0, 150.0), 0.0),
                UnitSpawn("shooter", "p2", "c_tank", Position(370.0, 150.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("factory" to 8L, "shooter" to 9L), 10L))
        val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(input)).context
        try {
            var q = 0L
            while (context.observe().units.single { it.unitId == "factory" }.health == 1000.0 && q < 200L)
                context.advance(Step(q++, 1.0, "sim-tick"))
            val before = context.observe().units.single { it.unitId == "factory" }
            assertEquals(507.0, before.health)
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("wounded", "p1", "factory", "upgrade_t2", context.world)))
            val limit = q + 2700L
            while (context.observe().units.single { it.unitId == "factory" }.typeId != "seaFactoryT2" && q < limit)
                context.advance(Step(q++, 1.0, "sim-tick"))
            val after = context.observe().units.single { it.unitId == "factory" }
            assertEquals("seaFactoryT2", after.typeId)
            assertEquals(before.health, after.health)
            assertEquals(before.position, after.position)
            assertEquals(9000L, context.observePlayer(context.world, "p1").balance)
            assertEquals(507.0, before.health)
        } finally { context.close() }
    }

    @Test fun native_t1_has_no_product_and_uses_the_ordinary_paid_cancellable_upgrade_to_t2() = WaterTestScene.withMap { map ->
        for (format in listOf("ini", "json", "hjson")) {
            val context = assertIs<InitResult.Accepted>(SimulationContext.initialize(SeaFactoryScene.scenario(map, format))).context
            try {
                assertTrue(context.observe().economy!!.queuedProduction["factory"].orEmpty().isEmpty())
                assertEquals("unsupported-production-type", assertIs<ActionResult.Rejected>(context.submit(
                    ProduceAction("early", "p1", "factory", "heavyBattleship", "a".repeat(32), context.world))).error.code)
                assertEquals(11000L, context.observePlayer(context.world, "p1").balance)
                assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("queue", "p1", "factory", "upgrade_t2", context.world)))
                assertEquals(9000L, context.observePlayer(context.world, "p1").balance)
                assertEquals("duplicate-upgrade", assertIs<ActionResult.Rejected>(context.submit(
                    UpgradeAction("duplicate", "p1", "factory", "upgrade_t2", context.world))).error.code)
                val first = context.advance(Step(0, 1.0, "sim-tick"))
                assertEquals(.0004f, first.upgrades!!.queues.getValue("factory").single().progress)
                assertIs<ActionResult.Accepted>(context.submit(CancelUpgradeAction("cancel", "p1", "factory", "upgrade_t2", context.world)))
                assertEquals(11000L, context.observePlayer(context.world, "p1").balance)
                assertEquals(1, first.upgrades!!.queues.getValue("factory").size)
                assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("again", "p1", "factory", "upgrade_t2", context.world)))
                var q = 1L
                while (context.observe().units.single().typeId != "seaFactoryT2" && q < 2700L)
                    context.advance(Step(q++, 1.0, "sim-tick"))
                val upgraded = context.observe().units.single()
                assertEquals("seaFactoryT2", upgraded.typeId)
                assertEquals(1000.0, upgraded.health)
                assertTrue(context.observe().upgrades!!.queues["factory"].orEmpty().isEmpty())
                assertEquals(9000L, context.observePlayer(context.world, "p1").balance)
                assertIs<ActionResult.Accepted>(context.submit(ProduceAction("ship", "p1", "factory", "heavyBattleship", "a".repeat(32), context.world)))
                assertEquals(3000L, context.observePlayer(context.world, "p1").balance)
                assertEquals("heavyBattleship", context.observe().economy!!.queuedProduction.getValue("factory").single().typeId)
            } finally { context.close() }
        }
    }
}

internal object SeaFactoryScene {
    fun scenario(map: MapDefinition, format: String = "ini", tier: String = "seaFactory"): Scenario {
        val root = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(
            root.resolve("naval-production/$format/production-package"))).value
        return WaterTestScene.scenario(map, MovementType.WATER, Position(500.0, 200.0)).copy(
            unitDefinitions = pack.units,
            units = listOf(UnitSpawn("factory", "p1", tier, Position(510.0, 150.0), 0.0)),
            combatContract = CombatContract(12345, -1, mapOf("factory" to 8L), 9L),
            economyContract = EconomyContract(mapOf("p1" to 11000L, "p2" to 0L)))
    }
}
