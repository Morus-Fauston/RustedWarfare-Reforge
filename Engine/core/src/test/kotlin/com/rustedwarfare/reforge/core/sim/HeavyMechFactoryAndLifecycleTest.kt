package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import java.nio.file.Path
import kotlin.test.*

class HeavyMechFactoryAndLifecycleTest {
    // Merged from HeavyMechFactoryLifecycleTest
    private fun SimulationContext.closed(block: (SimulationContext) -> Unit) {
        try { block(this) } finally { close() }
    }
    /** Explicit owned ordinary-shot instrument; the factory definitions and rates remain unchanged. */
    private fun armedScene(damage: Double): Scenario {
        val base = HeavyMechFactoryScene.scenario()
        val source = HeavyMechTestScene.declared()
        val shooter = UnitDefinition("instrument", source.className, 1.0, 1.0, 1, source.imagePath, 1.0,
            MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
            combat = CombatProfile(10000.0, 300.0, 1000000.0, 0.0, 360.0, 0.0,
                ProjectileProfile(damage, 70.0, 7.0), null, null, 1.0,
                recoil = WeaponRecoil(0.0, 4.0, 7.0)))
        return base.copy(unitDefinitions = base.unitDefinitions + (shooter.id to shooter),
            players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
            units = base.units + UnitSpawn("instrument", "p2", shooter.id, Position(450.0, 150.0), 270.0),
            combatContract = CombatContract(12345, -1, mapOf("factory" to 8L, "instrument" to 9L), 10L))
    }

    @Test fun half_health_upgrade_preserves_identity_and_converts_the_actual_damage_ratio() {
        HeavyMechTestScene.open(armedScene(900.0)).closed { context ->
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("damage", "p2", "instrument", "factory", context.world)))
            var q = 0L
            while (context.observe().units.single { it.unitId == "factory" }.health == 1800.0 && q < 80L)
                context.advance(Step(q++, 1.0, "sim-tick"))
            val before = context.observe().units.single { it.unitId == "factory" }
            assertEquals(900.0, before.health, "public weapons=${context.observe().combat?.weapons}; shots=${context.observe().projectiles}")
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("upgrade", "p1", "factory", "upgrade_t2", context.world)))
            for (step in q..q + 2600L) context.advance(Step(step, 1.0, "sim-tick"))
            val after = context.observe().units.single { it.unitId == before.unitId }
            assertEquals("mechFactoryT2", after.typeId)
            assertEquals(1550.0, after.health)
            assertEquals(3100.0, after.maxHealth)
            assertEquals(before.position, after.position)
            assertEquals(before.ownerPlayerId, after.ownerPlayerId)
            assertEquals(12000L, context.observePlayer(context.world, "p1").balance)
        }
    }

    @Test fun factory_death_refunds_all_mixed_pending_work_once_and_never_creates_a_tail_product() {
        HeavyMechTestScene.open(armedScene(2000.0)).closed { context ->
            assertIs<ActionResult.Accepted>(context.submit(ProduceAction("builder", "p1", "factory", "builder", "a".repeat(32), context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("upgrade", "p1", "factory", "upgrade_t2", context.world)))
            assertIs<ActionResult.Accepted>(context.submit(ProduceAction("mech", "p1", "factory", "mechGun", "b".repeat(32), context.world)))
            assertEquals(10900L, context.observePlayer(context.world, "p1").balance)
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("destroy", "p2", "instrument", "factory", context.world)))
            var q = 0L
            while (context.observe().units.single { it.unitId == "factory" }.alive && q < 80L)
                context.advance(Step(q++, 1.0, "sim-tick"))
            val ended = context.observe()
            assertFalse(ended.units.single { it.unitId == "factory" }.alive,
                "public weapons=${ended.combat?.weapons}; shots=${ended.projectiles}")
            assertEquals(16000L, context.observePlayer(context.world, "p1").balance)
            assertTrue(ended.economy!!.queuedProduction.values.all { it.isEmpty() })
            assertTrue(ended.upgrades!!.queues.values.all { it.isEmpty() })
            assertIs<ActionResult.Rejected>(context.submit(CancelUpgradeAction("late-cancel", "p1", "factory", "upgrade_t2", context.world)))
            for (step in q..q + 2600L) context.advance(Step(step, 1.0, "sim-tick"))
            assertEquals(16000L, context.observePlayer(context.world, "p1").balance)
            assertTrue(context.observe().units.none { it.unitId.startsWith("produced:") })
            assertEquals("mechFactory", context.observe().units.single { it.unitId == "factory" }.typeId)
            for (step in q + 2601L..q + 2700L) context.advance(Step(step, 1.0, "sim-tick"))
            assertEquals(16000L, context.observePlayer(context.world, "p1").balance)
            assertTrue(context.observe().units.none { it.unitId.startsWith("produced:") || it.typeId == "mechFactoryT2" })
            assertTrue(context.observe().units.none { it.unitId == "factory" })
        }
    }

    @Test fun insufficient_upgrade_is_atomic_and_cancelling_a_partly_worked_head_releases_only_its_price() {
        val base = HeavyMechFactoryScene.scenario()
        HeavyMechTestScene.open(base.copy(economyContract = EconomyContract(mapOf("p1" to 3999L, "p2" to 0L)))).closed { context ->
            assertEquals("insufficient-funds", assertIs<ActionResult.Rejected>(context.submit(
                UpgradeAction("poor", "p1", "factory", "upgrade_t2", context.world))).error.code)
            assertEquals(3999L, context.observePlayer(context.world, "p1").balance)
            assertTrue(context.observe().upgrades!!.queues.getValue("factory").isEmpty())
        }
        HeavyMechTestScene.open(base).closed { context ->
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("upgrade", "p1", "factory", "upgrade_t2", context.world)))
            assertIs<ActionResult.Accepted>(context.submit(ProduceAction("mech", "p1", "factory", "mechGun", "c".repeat(32), context.world)))
            val snapshot = context.advance(Step(0, 1.0, "sim-tick"))
            assertEquals(.0004f, snapshot.upgrades!!.queues.getValue("factory").single().progress)
            assertEquals(0f, snapshot.economy!!.queuedProduction.getValue("factory").single().progress)
            assertIs<ActionResult.Accepted>(context.submit(CancelUpgradeAction("cancel", "p1", "factory", "upgrade_t2", context.world)))
            assertEquals(15400L, context.observePlayer(context.world, "p1").balance)
            assertIs<ActionResult.Rejected>(context.submit(CancelUpgradeAction("again", "p1", "factory", "upgrade_t2", context.world)))
            val next = context.advance(Step(1, 1.0, "sim-tick"))
            assertEquals(.0012f, next.economy!!.queuedProduction.getValue("factory").single().progress)
            assertEquals(.0004f, snapshot.upgrades.queues.getValue("factory").single().progress)
            assertEquals(15400L, context.observePlayer(context.world, "p1").balance)
        }
    }

    // Merged from HeavyMechFactoryUpgradeTest
    @Test fun cancelling_mixed_work_refunds_only_the_matching_items_and_keeps_the_earlier_product() {
        val context = HeavyMechTestScene.open(HeavyMechFactoryScene.scenario())
        try {
            for (action in listOf(
                ProduceAction("first-builder", "p1", "factory", "builder", "c".repeat(32), context.world),
                UpgradeAction("upgrade", "p1", "factory", "upgrade_t2", context.world),
                ProduceAction("second-builder", "p1", "factory", "builder", "f".repeat(32), context.world),
                ProduceAction("mech", "p1", "factory", "mechGun", "d".repeat(32), context.world)))
                assertIs<ActionResult.Accepted>(context.submit(action))
            assertEquals(10400L, context.observePlayer(context.world, "p1").balance)
            assertEquals("duplicate-upgrade", assertIs<ActionResult.Rejected>(context.submit(
                UpgradeAction("duplicate", "p1", "factory", "upgrade_t2", context.world))).error.code)
            for (q in 0L..99L) context.advance(Step(q, 1.0, "sim-tick"))
            val before = context.observe()
            assertIs<ActionResult.Accepted>(context.submit(CancelProductionAction("cancel-builder", "p1", "factory", "builder", context.world)))
            assertEquals(10900L, context.observePlayer(context.world, "p1").balance)
            val afterProduct = context.observe().economy!!.queuedProduction.getValue("factory")
            assertEquals(listOf("c".repeat(32), "d".repeat(32)), afterProduct.map { it.unitNonce })
            assertEquals(before.economy!!.queuedProduction.getValue("factory").first(), afterProduct.first())
            assertIs<ActionResult.Accepted>(context.submit(CancelUpgradeAction("cancel-upgrade", "p1", "factory", "upgrade_t2", context.world)))
            assertEquals(14900L, context.observePlayer(context.world, "p1").balance)
            assertEquals("empty-upgrade-queue", assertIs<ActionResult.Rejected>(context.submit(
                CancelUpgradeAction("cancel-empty", "p1", "factory", "upgrade_t2", context.world))).error.code)
            assertEquals(14900L, context.observePlayer(context.world, "p1").balance)
            assertTrue(context.observe().upgrades!!.queues["factory"].orEmpty().isEmpty())
            assertEquals(1, before.upgrades!!.queues.getValue("factory").size, "Earlier mixed queue snapshots remain stable")
            for (q in 100L..1500L) context.advance(Step(q, 1.0, "sim-tick"))
            val units = context.observe().units
            assertTrue(units.any { it.unitId == "produced:p1:${"c".repeat(32)}" })
            assertTrue(units.any { it.unitId == "produced:p1:${"d".repeat(32)}" })
            assertTrue(units.none { it.unitId == "produced:p1:${"f".repeat(32)}" })
            assertEquals("mechFactory", units.single { it.unitId == "factory" }.typeId)
            assertEquals(14900L, context.observePlayer(context.world, "p1").balance)
        } finally { context.close() }
    }

    @Test fun production_and_upgrade_share_one_fifo_head_in_both_enqueue_orders() {
        for (productionFirst in listOf(true, false)) {
            val context = HeavyMechTestScene.open(HeavyMechFactoryScene.scenario())
            try {
                fun builder() = assertIs<ActionResult.Accepted>(context.submit(ProduceAction("builder", "p1", "factory", "builder", "c".repeat(32), context.world)))
                fun upgrade() = assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("upgrade", "p1", "factory", "upgrade_t2", context.world)))
                if (productionFirst) { builder(); upgrade() } else { upgrade(); builder() }
                assertIs<ActionResult.Accepted>(context.submit(ProduceAction("mech", "p1", "factory", "mechGun", "d".repeat(32), context.world)))
                assertEquals(10900L, context.observePlayer(context.world, "p1").balance)
                assertIs<ActionResult.Rejected>(context.submit(ProduceAction("too-early", "p1", "factory", "mechHeavyMissile", "e".repeat(32), context.world)))
                val first = context.advance(Step(0, 1.0, "sim-tick"))
                assertEquals(if (productionFirst) 0f else .0004f, first.upgrades!!.queues.getValue("factory").single().progress)
                assertEquals(if (productionFirst) .002f else 0f, first.economy!!.queuedProduction.getValue("factory").first().progress)
                assertEquals(0f, first.economy!!.queuedProduction.getValue("factory")[1].progress)
                var sawUpgrade = false
                var sawBuilder = false
                var sawMech = false
                for (q in 1L..4500L) {
                    val observed = context.advance(Step(q, 1.0, "sim-tick"))
                    if (!sawBuilder && observed.units.any { it.unitId == "produced:p1:${"c".repeat(32)}" }) {
                        sawBuilder = true
                        if (productionFirst) {
                            assertEquals("mechFactory", observed.units.single { it.unitId == "factory" }.typeId)
                            assertEquals(0f, observed.upgrades!!.queues.getValue("factory").single().progress,
                                "The completion tick must not advance the following upgrade")
                        } else assertTrue(sawUpgrade)
                    }
                    if (observed.events.any { it.kind == "upgrade-completed" }) {
                        sawUpgrade = true
                        assertEquals(0f, observed.economy!!.queuedProduction.getValue("factory").first().progress,
                            "The completion tick must not advance the following product")
                        if (productionFirst) assertTrue(sawBuilder)
                    }
                    if (observed.units.any { it.unitId == "produced:p1:${"d".repeat(32)}" }) { sawMech = true; break }
                }
                assertTrue(sawBuilder && sawUpgrade && sawMech, "productionFirst=$productionFirst")
                assertEquals(10900L, context.observePlayer(context.world, "p1").balance)
            } finally { context.close() }
        }
    }

    @Test fun a_paid_t1_upgrade_completes_as_the_same_selected_factory_with_t2_products() {
        val context = HeavyMechTestScene.open(HeavyMechFactoryScene.scenario())
        try {
            assertIs<ActionResult.Accepted>(context.submit(SelectAction("select", "p1", "factory", context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("upgrade", "p1", "factory", "upgrade_t2", context.world)))
            assertEquals(12000L, context.observePlayer(context.world, "p1").balance)
            var completed = false
            for (q in 0L..2600L) {
                val observed = context.advance(Step(q, 1.0, "sim-tick"))
                if (observed.events.any { it.kind == "upgrade-completed" }) { completed = true; break }
            }
            assertTrue(completed)
            val unit = context.observe().units.single()
            assertEquals("factory", unit.unitId)
            assertEquals("mechFactoryT2", unit.typeId)
            assertEquals("p1", unit.ownerPlayerId)
            assertEquals(Position(270.0, 150.0), unit.position)
            assertEquals(3100.0, unit.health)
            assertEquals(12000L, context.observePlayer(context.world, "p1").balance)
            assertIs<ActionResult.Accepted>(context.submit(ProduceAction("heavy", "p1", "factory", "mechHeavyMissile", "b".repeat(32), context.world)))
            assertEquals(3500L, context.observePlayer(context.world, "p1").balance)
        } finally { context.close() }
    }

    // Merged from HeavyMechProductionTest
    @Test fun a_builder_builds_t1_upgrades_t2_and_produces_a_heavy_that_exits_and_fights_ground_and_real_air() {
        for (format in listOf("ini", "json", "hjson")) {
            val base = HeavyMechFactoryScene.scenario(format)
            val helicopter = HelicopterCombatScene.unit()
            val scene = base.copy(unitDefinitions = base.unitDefinitions + ("helicopter" to helicopter),
                units = listOf(UnitSpawn("worker", "p1", "builder", Position(190.0, 150.0), 90.0),
                    UnitSpawn("ground", "p2", "mechGun", Position(650.0, 250.0), 270.0),
                    UnitSpawn("air", "p2", "helicopter", Position(650.0, 450.0), 270.0)),
                combatContract = CombatContract(12345, -1, mapOf("worker" to 8L, "ground" to 9L, "air" to 10L), 11L))
            val context = HeavyMechTestScene.open(scene)
            try {
                var q = 0L
                val factory = "constructed:p1:${"a".repeat(32)}"
                val heavy = "produced:p1:${"b".repeat(32)}"
                val firedAt = mutableSetOf<String>()
                fun tick(): Observation = context.advance(Step(q++, 1.0, "sim-tick")).also { observed ->
                    for (event in observed.projectileEvents.filter { it.kind == "born" && it.projectile.sourceUnitId == heavy }) {
                        val shot = event.projectile
                        if (shot.targetUnitId == "ground" && shot.sourceWeaponName == "smallLaser") firedAt += "ground"
                        if (shot.targetUnitId == "air" && shot.sourceWeaponName in setOf("2", "3")) firedAt += "air"
                    }
                }
                assertIs<ActionResult.Accepted>(context.submit(BuildAction("build", "p1", "worker", "mechFactory", Position(270.0, 150.0), "a".repeat(32), context.world)))
                tick()
                assertEquals(15000L, context.observePlayer(context.world, "p1").balance)
                assertEquals("factory-under-construction", assertIs<ActionResult.Rejected>(context.submit(
                    UpgradeAction("unfinished", "p1", factory, "upgrade_t2", context.world))).error.code)
                assertEquals(15000L, context.observePlayer(context.world, "p1").balance)
                val constructionLimit = q + 1500
                while (context.observe().units.single { it.unitId == factory }.constructionProgress < 1f && q < constructionLimit) tick()
                assertEquals(1f, context.observe().units.single { it.unitId == factory }.constructionProgress)
                assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("upgrade", "p1", factory, "upgrade_t2", context.world)))
                assertEquals(11000L, context.observePlayer(context.world, "p1").balance)
                val upgradeLimit = q + 2700
                while (context.observe().units.single { it.unitId == factory }.typeId != "mechFactoryT2" && q < upgradeLimit) tick()
                assertEquals("mechFactoryT2", context.observe().units.single { it.unitId == factory }.typeId)
                assertIs<ActionResult.Accepted>(context.submit(ProduceAction("produce", "p1", factory, "mechHeavyMissile", "b".repeat(32), context.world)))
                assertEquals(2500L, context.observePlayer(context.world, "p1").balance)
                val productionLimit = q + 1900
                while (context.observe().units.none { it.unitId == heavy } && q < productionLimit) tick()
                val born = context.observe().units.single { it.unitId == heavy }
                assertEquals(ShieldObservation(500f, 500f), born.shield,
                    "Normal paid production uses the same full shield initialization as initial spawns")
                assertEquals(Position(277.0, 149.0), born.position)
                assertEquals(4, assertNotNull(born.mechPose).legs.size)
                assertNull(born.flightPose)
                repeat(240) { tick() }
                assertTrue(context.observe().units.single { it.unitId == heavy }.position.y > 210.0)
                assertEquals(0f, context.observe().production!!.units.single { it.unitId == heavy }.birthRemaining)
                assertIs<ActionResult.Accepted>(context.submit(SelectAction("select", "p1", heavy, context.world)))
                assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", heavy, Position(500.0, 350.0), context.world)))
                repeat(20) { tick() }
                assertIs<ActionResult.Accepted>(context.submit(StopAction("stop", "p1", heavy, context.world)))
                repeat(30) { tick() }
                assertEquals(0.0, context.observe().units.single { it.unitId == heavy }.speed)
                for (target in listOf("ground", "air")) {
                    // Multi-targeting may already have killed AIR during the explicit ground attack.
                    if (context.observe().units.single { it.unitId == target }.alive)
                        assertIs<ActionResult.Accepted>(context.submit(AttackAction("attack-$target", "p1", heavy, target, context.world)))
                    val limit = q + 3000
                    while (context.observe().units.single { it.unitId == target }.alive && q < limit) {
                        tick()
                    }
                    assertTrue(target in firedAt, "$format $target must receive its corresponding weapon")
                    assertFalse(context.observe().units.single { it.unitId == target }.alive, "$format $target")
                }
                assertTrue(context.observe().units.single { it.unitId == heavy }.alive)
                assertEquals(2500L, context.observePlayer(context.world, "p1").balance)
            } finally { context.close() }
        }
    }

    // Merged from HeavyMechTransactionTest
    @Test fun a_later_real_projectile_overflow_rolls_back_four_leg_gait_sliding_and_authorized_history_before_retry() {
        val base = GroundTestContent.scene(5f)
        val artillery = base.unitDefinitions.getValue("c_turret_t1_artillery")
        val bad = UpgradeTestContent.variant(artillery, id = "high-flight", combat = artillery.combat!!.let { it.copy(
            turretTurnSpeed = 0.0, turretTurnAcceleration = 0.0,
            projectile = it.projectile.copy(ground = it.projectile.ground!!.copy(initialVerticalSpeed = Float.MAX_VALUE))) })
        val dummy = base.unitDefinitions.getValue("dummy")
        val heavy = HeavyMechTestScene.declared()
        val scene = base.copy(unitDefinitions = base.unitDefinitions + mapOf(bad.id to bad, heavy.id to heavy,
                dummy.id to UpgradeTestContent.variant(dummy, radius = 1.0)),
            players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
            units = base.units + listOf(UnitSpawn("zz", "p2", bad.id, Position(430.0, 150.0), 270.0, Float.MAX_VALUE.toDouble()),
                UnitSpawn("c", "p1", "dummy", Position(430.0, 270.0), 0.0),
                UnitSpawn("heavy", "p1", heavy.id, Position(110.0, 350.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("t" to 11L, "z" to 12L, "zz" to 13L, "c" to 14L, "heavy" to 15L), 16L),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false))
        val contexts = List(2) { assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context }
        try {
            for (context in contexts) {
                context.enableMotionDiagnostics(context.world)
                context.enablePathDiagnostics(context.world)
                assertIs<ActionResult.Accepted>(context.submit(MoveAction("slide", "p1", "heavy", Position(510.0, 350.0), context.world)))
                assertIs<ActionResult.Accepted>(context.submit(AttackAction("target", "p1", "t", "z", context.world)))
            }
            val commandPaths = contexts.map { context -> context.drainPathDiagnostics(context.world).map {
                it.copy(inputPreparationNanos = 0, searchNanos = 0)
            } }
            assertEquals(commandPaths[1], commandPaths[0], "Immediate Move command paths precede the candidate step")
            val failed = contexts[0]
            val before = failed.observe()
            val player = failed.observePlayer(failed.world, "p1")
            val knowledge = failed.knowledgeSnapshot(failed.world, "p1")
            val vision = failed.visionSnapshot(failed.world, "p1")
            repeat(2) {
                val error = assertFailsWith<IllegalArgumentException> { failed.advance(Step(0, 1.0, "sim-tick")) }
                assertTrue(error.message.orEmpty().contains("Projectile"), error.message)
                assertSame(before, failed.observe())
                assertSame(player, failed.observePlayer(failed.world, "p1"))
                assertSame(knowledge, failed.knowledgeSnapshot(failed.world, "p1"))
                assertSame(vision, failed.visionSnapshot(failed.world, "p1"))
                assertTrue(failed.drainMotionDiagnostics(failed.world).isEmpty())
                assertTrue(failed.drainPathDiagnostics(failed.world).isEmpty())
            }
            for (context in contexts) assertIs<ActionResult.Accepted>(context.submit(AttackAction("correct", "p2", "zz", "c", context.world)))
            for (q in 0L..6L) {
                val expected = contexts[1].advance(Step(q, 1.0, "sim-tick"))
                val actual = failed.advance(Step(q, 1.0, "sim-tick"))
                assertEquals(expected.units, actual.units)
                assertEquals(expected.combat, actual.combat)
                assertEquals(expected.projectiles, actual.projectiles)
                assertEquals(expected.projectileEvents, actual.projectileEvents)
                assertEquals(expected.events, actual.events)
                assertEquals(expected.actionResults, actual.actionResults)
            }
            val advanced = failed.observe().units.single { it.unitId == "heavy" }
            assertTrue(advanced.position.x > 110.0)
            assertTrue(advanced.mechPose!!.legs.any { it.height > .1 })
            assertEquals(before.units.single { it.unitId == "heavy" }.position, Position(110.0, 350.0))
            assertEquals(contexts[1].drainMotionDiagnostics(contexts[1].world), failed.drainMotionDiagnostics(failed.world))
            val expectedSearches = contexts[1].drainPathDiagnostics(contexts[1].world)
            val actualSearches = failed.drainPathDiagnostics(failed.world)
            assertTrue(expectedSearches.isNotEmpty())
            assertEquals(expectedSearches.map { it.copy(inputPreparationNanos = 0, searchNanos = 0) },
                actualSearches.map { it.copy(inputPreparationNanos = 0, searchNanos = 0) })
        } finally { contexts.forEach { it.close() } }
    }
}

internal object HeavyMechFactoryScene {
    fun scenario(format: String = "json"): Scenario {
        val root = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val loaded = ContentLoader.loadContentPacks(listOf(root.resolve("heavy-mech-production/$format/production-package")))
        val content = assertIs<ContentResult.Success<LoadedContentSet>>(loaded, loaded.toString()).value
        return HeavyMechTestScene.scenario().copy(scenarioId = "heavy-factory-upgrade",
            unitDefinitions = content.units,
            units = listOf(UnitSpawn("factory", "p1", "mechFactory", Position(270.0, 150.0), 0.0)),
            combatContract = CombatContract(12345, -1, mapOf("factory" to 8L), 9L),
            economyContract = EconomyContract(mapOf("p1" to 16000L, "p2" to 0L)))
    }
}
