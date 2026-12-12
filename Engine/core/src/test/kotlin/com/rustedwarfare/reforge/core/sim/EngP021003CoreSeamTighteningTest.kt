package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.content.*
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * ENG-P021-003 end-to-end verification:
 * 1. Air transport Shift-queued pipeline: load -> move -> point-landing unload -> follow-up move,
 *    handled natively inside [Transport.advance] without host taskQueue swapping.
 * 2. Exhibition pedestal vertical pose guard (`!freezeVerticalPose`) keeps showcase dropship aloft.
 * 3. Single upgrade ledger: factory production/upgrade FIFO mutual exclusion, non-factory branch
 *    upgrade cancellation refund and death refund via single [ProductionLedger], with zero leakage
 *    into `EconomyObservation.queuedProduction`.
 * 4. Unified ammunition queue & blink effect seams (`CustomUnitActions.AmmoQueueEffect` /
 *    `CustomUnitActions.BlinkEffect`): nuclear silo + attachment anti-nuke refunds, authoritative
 *    blocked-landing protection, and atomic candidate-step rollback on injected failure.
 */
class EngP021003CoreSeamTighteningTest {

    private fun openLandMap(w: Int = 36, h: Int = 36, blockedCells: Set<Pair<Int, Int>> = emptySet()): MapDefinition {
        val land = BooleanArray(w * h) { idx -> (idx % w to idx / w) in blockedCells }
        val water = BooleanArray(w * h) { true }
        val hover = BooleanArray(w * h) { idx -> (idx % w to idx / w) in blockedCells }
        val gids = IntArray(w * h) { 1 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = gids,
            blocking = BlockingGrid(w, h, land),
            waterBlockingOverride = BlockingGrid(w, h, water),
            hoverBlockingOverride = BlockingGrid(w, h, hover),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, hover),
        )
    }

    private fun coreUnits(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadBuiltInCoreContentSet()).value.units

    private fun makeScenario(
        id: String,
        map: MapDefinition,
        units: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        p1Balance: Long = 50_000L,
        nukesEnabled: Boolean = true,
    ): Scenario = Scenario(
        scenarioId = id,
        map = map,
        unitDefinitions = units,
        players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
        units = spawns,
        coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
        timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
        movementContract = MovementContract(16.0, 4.0),
        combatContract = CombatContract(
            worldSeed = 2026003,
            initialFrameCounter = -1,
            unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
            nextObjectId = spawns.size + 40L,
        ),
        economyContract = EconomyContract(mapOf("p1" to p1Balance, "p2" to 0L)),
        nukesEnabled = nukesEnabled,
    )

    @Test
    fun air_transport_shift_queued_load_move_land_unload_and_follow_up_move_succeeds_natively() {
        val defs = coreUnits()
        val map = openLandMap()
        val scenario = makeScenario(
            id = "eng-p021-003-transport-queue",
            map = map,
            units = defs,
            spawns = listOf(
                UnitSpawn("drop", "p1", "dropship", Position(120.0, 120.0), 0.0, height = 0.0),
                UnitSpawn("tank", "p1", "c_tank", Position(128.0, 120.0), 0.0),
                UnitSpawn("pedestalDrop", "p1", "dropship", Position(500.0, 500.0), 0.0, height = 0.0, exhibitionPedestal = true),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            val initialPedestalHeight = ctx.observePlayer(ctx.world, "p1").units.single { it.unitId == "pedestalDrop" }.height
            // 1. Load nearby tank into dropship.
            assertIs<ActionResult.Accepted>(
                ctx.submit(LoadAction("load-1", "p1", "drop", "tank", LoadDirection.UP, ctx.world)),
            )
            // 2. Shift-queue waypoint move across terrain.
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("move-1", "p1", "drop", Position(240.0, 120.0), ctx.world, append = true)),
            )
            // 3. Shift-queue point landing unload at (320, 120).
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnloadAction("unload-1", "p1", "drop", true, ctx.world, target = Position(320.0, 120.0), append = true)),
            )
            // 4. Shift-queue follow-up move to (440, 200) AFTER unload finishes.
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("move-2", "p1", "drop", Position(440.0, 200.0), ctx.world, append = true)),
            )

            var unloadedSeen = false
            for (step in 1L..700L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                if (obs.events.any { it.kind == "unit-unloaded" && it.unitId == "tank" }) {
                    unloadedSeen = true
                }
            }
            assertTrue(unloadedSeen, "Dropship must natively land and unload queued UNLOAD task")
            val finalObs = ctx.observePlayer(ctx.world, "p1")
            val drop = finalObs.units.single { it.unitId == "drop" }
            val tank = finalObs.units.single { it.unitId == "tank" }
            val pedestal = finalObs.units.single { it.unitId == "pedestalDrop" }
            assertEquals(0, drop.transport?.passengerCount, "Dropship bay must be empty after unload")
            assertNull(tank.carriedBy, "Tank must be released on the ground")
            // Dropship must have popped UNLOAD and proceeded to the follow-up move destination (440, 200).
            assertTrue(
                ScreenPlane.distanceSquared(drop.position, Position(440.0, 200.0)) < 35.0 * 35.0,
                "Dropship must continue to follow-up Shift move after UNLOAD pops; actual=${drop.position}",
            )
            // Exhibition pedestal vertical pose guard must stay intact.
            assertEquals(initialPedestalHeight, pedestal.height, "Exhibition pedestal dropship must keep frozen altitude")

            // 5. Verify Shift-queued LoadAction(append=true) hits Transport.validateLoadAdmission(queued=true)
            // for both valid passenger (c_tank) and invalid passenger (dropship cannot load another carrier).
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("m-pre", "p1", "drop", Position(420.0, 200.0), ctx.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(LoadAction("q-load-ok", "p1", "drop", "tank", LoadDirection.UP, ctx.world, append = true)),
            )
            val badQueuedLoad = ctx.submit(
                LoadAction("q-load-bad", "p1", "drop", "pedestalDrop", LoadDirection.UP, ctx.world, append = true),
            )
            assertEquals("invalid-passenger", assertIs<ActionResult.Rejected>(badQueuedLoad).error.code)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun amphibious_hovercraft_shift_queued_unload_and_follow_up_move_succeeds_natively() {
        val defs = coreUnits()
        val map = openLandMap()
        val scenario = makeScenario(
            id = "eng-p021-003-hovercraft-queue",
            map = map,
            units = defs,
            spawns = listOf(
                UnitSpawn("hc", "p1", "hovercraft", Position(120.0, 120.0), 0.0),
                UnitSpawn("tank", "p1", "c_tank", Position(128.0, 120.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            assertIs<ActionResult.Accepted>(
                ctx.submit(LoadAction("hc-load", "p1", "hc", "tank", LoadDirection.UP, ctx.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnloadAction("hc-unload", "p1", "hc", true, ctx.world, target = Position(220.0, 120.0), append = true)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("hc-after", "p1", "hc", Position(320.0, 180.0), ctx.world, append = true)),
            )
            var unloaded = false
            for (step in 1L..550L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                if (obs.events.any { it.kind == "unit-unloaded" && it.unitId == "tank" }) unloaded = true
            }
            assertTrue(unloaded, "Hovercraft must unload queued UNLOAD task natively")
            val hc = ctx.observePlayer(ctx.world, "p1").units.single { it.unitId == "hc" }
            assertEquals(0, hc.transport?.passengerCount)
            assertTrue(
                ScreenPlane.distanceSquared(hc.position, Position(320.0, 180.0)) < 35.0 * 35.0,
                "Hovercraft must continue follow-up move after UNLOAD pops; actual=${hc.position}",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun single_upgrade_ledger_enforces_factory_fifo_exclusion_and_non_factory_branch_refunds() {
        val defs = coreUnits()
        val map = openLandMap()
        val scenario = makeScenario(
            id = "eng-p021-003-single-upgrade-ledger",
            map = map,
            units = defs,
            spawns = listOf(
                UnitSpawn("fac", "p1", "landFactory", Position(140.0, 140.0), 0.0),
                UnitSpawn("tur", "p1", "c_turret_t1", Position(260.0, 140.0), 0.0),
            ),
            p1Balance = 20_000L,
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            // Pure non-factory turret must NOT appear in EconomyObservation.queuedProduction.
            val initialEcon = checkNotNull(ctx.observe().economy)
            assertTrue("fac" in initialEcon.queuedProduction)
            assertFalse("tur" in initialEcon.queuedProduction, "Non-factory upgrade building must not leak into queuedProduction")

            // Factory FIFO mutual exclusion: enqueue production first, then factory upgrade.
            assertIs<ActionResult.Accepted>(
                ctx.submit(ProduceAction("p-tank", "p1", "fac", "c_tank", "1".repeat(32), ctx.world)),
            )
            val facUpgradeKey = checkNotNull(defs.getValue("landFactory").upgrades).actions.first().actionKey
            assertIs<ActionResult.Accepted>(
                ctx.submit(UpgradeAction("u-fac", "p1", "fac", facUpgradeKey, ctx.world)),
            )
            // Non-factory turret: enqueue two branch upgrades, then cancel second and verify exact refund.
            assertIs<ActionResult.Accepted>(
                ctx.submit(UpgradeAction("u-tur-1", "p1", "tur", "upgrade_gun", ctx.world)),
            )
            val balanceAfterFirst = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            assertIs<ActionResult.Accepted>(
                ctx.submit(UpgradeAction("u-tur-2", "p1", "tur", "upgrade_artillery", ctx.world)),
            )
            val balanceAfterSecond = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            assertTrue(balanceAfterSecond < balanceAfterFirst)
            assertIs<ActionResult.Accepted>(
                ctx.submit(CancelUpgradeAction("cu-tur-2", "p1", "tur", "upgrade_artillery", ctx.world)),
            )
            assertEquals(balanceAfterFirst, ctx.observePlayer(ctx.world, "p1").balance, "Cancelled branch upgrade must refund exact price")

            // Step 5 ticks: factory upgrade stays at 0f while production is at head; turret upgrade advances.
            for (step in 1L..5L) ctx.advance(Step(step, 1.0, "sim-tick"))
            val obs = ctx.observePlayer(ctx.world, "p1")
            val facUpg = obs.upgradeQueues.single { it.unitId == "fac" }.items.single()
            val turUpg = obs.upgradeQueues.single { it.unitId == "tur" }.items.single()
            assertEquals(0f, facUpg.progress, "Factory upgrade must wait behind production at FIFO head")
            assertTrue(turUpg.progress > 0f, "Non-factory turret upgrade must advance in single ledger")

            // Destroy turret via lethal damage on next step and verify full upgrade refund + event.
            val balBeforeKill = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            val gunPrice = checkNotNull(defs.getValue("c_turret_t1").upgrades).actions.single { it.actionKey == "upgrade_gun" }.price
            ctx.units.getValue("tur").let { t ->
                t.health = -1.0
                t.deathPending = true
            }
            val killObs = ctx.advance(Step(6L, 1.0, "sim-tick"))
            assertTrue(killObs.events.any { it.kind == "upgrade-refunded" && it.unitId == "tur" })
            assertEquals(balBeforeKill + gunPrice, ctx.observePlayer(ctx.world, "p1").balance)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun unified_ammo_and_blink_seams_refund_on_death_block_impassable_and_rollback_atomically() {
        val defs = coreUnits()
        val blockedTarget = setOf(18 to 10)
        val map = openLandMap(blockedCells = blockedTarget)
        val scenario = makeScenario(
            id = "eng-p021-003-ammo-blink-rollback",
            map = map,
            units = defs,
            spawns = listOf(
                UnitSpawn("silo", "p1", "nukeLauncherC", Position(140.0, 200.0), 0.0),
                UnitSpawn(
                    "spider",
                    "p1",
                    "modularSpider",
                    Position(280.0, 200.0),
                    90.0,
                    initialAttachmentOverrides = mapOf(1 to "modularSpider_antinuke", 2 to "modularSpider_blink"),
                ),
            ),
            p1Balance = 80_000L,
            nukesEnabled = true,
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            // 1. Nuclear silo queues nuke build -> atomic rollback check -> dies -> exact refund + unit-action-refunded.
            val balBeforeNuke = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("nuke-1", "p1", "silo", "buildNuke", ctx.world)),
            )
            val balAfterNuke = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            assertEquals(balBeforeNuke - 11_000L, balAfterNuke)

            // 2. Attachment anti-nuke module queues round + cancels with exact refund via AmmoQueueEffect.
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("sel-1", "p1", "spider", "selectSlot1", ctx.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("an-1", "p1", "spider", "buildAntiNuke", ctx.world)),
            )
            val balAfterAntiNuke = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            assertEquals(balAfterNuke - 3_000L, balAfterAntiNuke)
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("an-cancel", "p1", "spider", "buildAntiNuke", ctx.world, cancelQueued = true)),
            )
            assertEquals(balAfterNuke, ctx.observePlayer(ctx.world, "p1").balance)

            // 3. Attachment blink module rejects blocked cell (18, 10) -> world (370, 210) via BlinkEffect.
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("sel-2", "p1", "spider", "selectSlot2", ctx.world)),
            )
            val blockedBlink = ctx.submit(
                UnitAction("blink-bad", "p1", "spider", "blink", ctx.world, target = Position(370.0, 210.0)),
            )
            assertEquals("action-target-impassable", assertIs<ActionResult.Rejected>(blockedBlink).error.code)

            // 4. Queue valid blink, verify atomic rollback on injected failure, then advance normally.
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("blink-ok", "p1", "spider", "blink", ctx.world, target = Position(340.0, 260.0))),
            )
            val snapBefore = ctx.observe()
            val playerBefore = ctx.observePlayer(ctx.world, "p1")
            assertFailsWith<IllegalStateException> {
                ctx.advanceInternal(Step(1L, 1.0, "sim-tick"), materializeObservation = true, injectFailureAfterUpdate = true) {}
            }
            assertSame(snapBefore, ctx.observe(), "Failed candidate step must not publish partial observation")
            assertSame(playerBefore, ctx.observePlayer(ctx.world, "p1"))
            assertEquals(balAfterNuke, ctx.observePlayer(ctx.world, "p1").balance)

            // 5. Advance normally until attachment blink completes teleport, then kill silo and confirm nuke refund.
            var teleported = false
            for (step in 1L..250L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                if (obs.events.any { it.kind == "teleported" && it.unitId == "spider" }) {
                    teleported = true
                    break
                }
            }
            assertTrue(teleported, "AttachmentBlink must complete teleport via unified BlinkEffect")
            val spiderAfter = ctx.observePlayer(ctx.world, "p1").units.single { it.unitId == "spider" }
            assertEquals(Position(340.0, 260.0), spiderAfter.position)

            val balBeforeSiloDeath = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            ctx.units.getValue("silo").let { s ->
                s.health = -1.0
                s.deathPending = true
            }
            val deathObs = ctx.advance(Step(251L, 1.0, "sim-tick"))
            assertTrue(deathObs.events.any { it.kind == "unit-action-refunded" && it.unitId == "silo" })
            assertEquals(balBeforeSiloDeath + 11_000L, ctx.observePlayer(ctx.world, "p1").balance)
        } finally {
            ctx.close()
        }
    }
}
