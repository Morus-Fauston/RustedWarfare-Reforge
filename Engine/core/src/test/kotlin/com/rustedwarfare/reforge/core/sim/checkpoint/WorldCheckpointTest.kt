package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.content.BuildProfile
import com.rustedwarfare.reforge.core.ai.TacticalBattle
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapStartingUnit
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class WorldCheckpointTest {
    @TempDir lateinit var directory: Path
    private val saves get() = MatchSaveRepository(directory)
    private val header = SaveSlotHeader("slot-1", SaveMatchMode.SKIRMISH, "bay", "Bay", 1238,
        1238.0 / 60, "1 vs 1", 1800000000000L, "v1.2.3", "a".repeat(64), listOf("base"))
    private val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == "bay" }

    @Test fun savedSeatStreamContinuesTheOriginalSequence() {
        for (seed in listOf(0L, 2026003L, Long.MIN_VALUE, -1L, Long.MAX_VALUE)) {
            val live = SeatRandom(seed)
            val original = Random(seed)
            repeat(31) {
                assertEquals(original.nextInt(113), live.nextInt(113))
                assertEquals(original.nextLong(), live.nextLong())
                assertEquals(original.nextDouble().toRawBits(), live.nextDouble().toRawBits())
            }
            saves.save(header) { live.writeTo(this) }
            val restored = assertNotNull(saves.load(header.slotId, rules) { SeatRandom.readFrom(this) }.value)
            repeat(1024) { assertEquals(original.nextLong(), restored.nextLong()) }
        }
    }

    @Test fun launchContractRebindsVerifiedMapAndDefinitions() {
        val input = com.rustedwarfare.reforge.core.ai.TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        saves.save(header) { writeScenario(input) }
        val restored = assertNotNull(saves.load(header.slotId, rules) {
            readScenario(input.map, input.unitDefinitions)
        }.value)
        assertEquals(input.maintenanceContract?.basePrices, restored.maintenanceContract?.basePrices)
        assertEquals(input, restored.copy(maintenanceContract = input.maintenanceContract))
        val different = com.rustedwarfare.reforge.core.ai.TacticalBattle.scenario(64, 64,
            listOf(8 to 8, 54 to 54), water = setOf(14 to 14))
        assertNull(saves.load(header.slotId, rules) { readScenario(different.map, input.unitDefinitions) }.value)
    }

    @Test fun productionRestoresTheFractionalCarryQueueAndConsumedNonces() {
        val input = com.rustedwarfare.reforge.core.ai.TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        val factory = FactoryProductionSpec("p1", "tank", BuildProfile(30, 0.25f))
        val nonce = "b".repeat(32)
        for (precise in listOf(false, true)) {
            var live = ProductionLedger.initial(mapOf("p1" to 101L), mapOf("f" to factory), incomeEnabled = precise)
            if (precise) live = live.creditIncome("p1", 0.75f)
            live = assertIs<ProductionChange.Accepted>(live.enqueue("f", "tank", nonce)).ledger
            live = live.advance("f").ledger
            saves.save(header) { StateWriter(this).writeProductionLedger(live) }
            var loaded = assertNotNull(saves.load(header.slotId, rules) {
                StateReader(this, input.map, input.unitDefinitions).readProductionLedger()
            }.value)
            assertEquals(live.rawPreciseBalances, loaded.rawPreciseBalances)
            assertEquals(0.25f, loaded.queue("f").single().progress)
            if (precise) loaded = loaded.creditIncome("p1", 0.25f)
            assertEquals(if (precise) 72L else 71L, loaded.balances.getValue("p1"))
            repeat(3) { loaded = loaded.advance("f").ledger }
            assertTrue(loaded.queue("f").isEmpty())
            assertEquals(ProductionChange.Rejected(ProductionError.DUPLICATE_NONCE), loaded.enqueue("f", "tank", nonce))
        }
    }

    @Test fun cancellationAndPollingKeepEachWorldAndBatchAttachedToItsOwnOrder() {
        val army = List(2) { UnitSpawn("tank$it", "p1", "c_tank", Position(300.0 + it * 70, 320.0), 0.0) }
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54), army)
        val live = TacticalBattle.open(input)
        try {
            val goal = Position(660.0, 650.0)
            val group = assertNotNull(live.requestGroupMove("p1", army.map { it.unitId }, goal, true))
            val queue = live.currentStepState.orders
            fun submit(id: String, owner: String, world: String, due: Long) {
                queue.enqueue(MoveAction(id, owner, "tank0", goal, live.world, due), group, "batch-$id", world)
            }
            submit("a", "p1", "west", 3)
            submit("b", "p2", "east", 3)
            submit("c", "p2", "west", 5)
            val copy = com.rustedwarfare.reforge.core.sim.runtime.ScheduledOrderQueue()
            queue.forkInto(copy)
            copy.cancelActor("p1")
            copy.cancelWorld("west") { error("explicit world lost") }
            val due = copy.pollDue(3).single()
            assertSame(group, due.group)
            assertEquals("batch-b", due.batchToken)
            assertEquals("east", due.worldId)
            assertTrue(copy.entries.isEmpty())
            assertEquals(3, queue.entries.size)
            assertEquals(listOf("a", "b"), queue.pollDue(3).map { it.action.actionId })
            queue.clear()
            assertTrue(queue.entries.isEmpty())
        } finally { live.close() }
    }

    @Test fun scheduledGroupOrdersBindToOneNewWorldAndKeepIdentity() {
        val army = List(2) { UnitSpawn("tank$it", "p1", "c_tank", Position(300.0 + it * 70, 320.0), 0.0) }
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54), army)
        val live = TacticalBattle.open(input)
        val restored = TacticalBattle.open(input)
        val goal = Position(660.0, 650.0)
        try {
            val group = assertNotNull(live.requestGroupMove("p1", army.map { it.unitId }, goal, true))
            army.forEach {
                val order = MoveAction("go-" + it.unitId, "p1", it.unitId, goal, live.world, 3, cohortEscort = true)
                assertIs<ActionResult.Accepted>(live.submitGroupMove(order, group))
            }
            saves.save(header) { StateWriter(this).writeOrders(live) }
            val result = saves.load(header.slotId, rules) {
                StateReader(this, input.map, input.unitDefinitions).readOrders(restored)
            }
            assertNotNull(result.value)
            val state = restored.currentStepState
            assertEquals(2, state.scheduledActions.size)
            val a = assertNotNull(state.orders.entries.first().group)
            assertNotSame(group, a)
            assertSame(a, state.orders.entries.last().group)
            assertSame(restored.world, a.world)
            assertTrue(state.scheduledActions.all { it.world === restored.world })
            repeat(6) {
                val tick = Step(it.toLong(), 1.0, "sim-tick")
                if (it == 3) {
                    assertFailsWith<IllegalStateException> { live.advanceInternal(tick, injectFailureAfterUpdate = true) {} }
                    assertEquals(2, live.currentStepState.orders.entries.size)
                    assertSame(group, live.currentStepState.orders.entries.first().group)
                }
                assertEquals(live.advance(tick).units.map { it.position }, restored.advance(tick).units.map { it.position })
            }
        } finally { live.close(); restored.close() }
    }

    @Test fun movingEntitiesKeepRegistrationOrderTaskQueuesAndRawSteering() {
        val army = List(3) { UnitSpawn("tank$it", "p1", "c_tank", Position(300.0 + it * 70, 320.0), 0.0) }
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54), army)
        val live = TacticalBattle.open(input)
        val restored = TacticalBattle.open(input)
        try {
            val goal = Position(655.0, 652.0)
            val group = assertNotNull(live.requestGroupMove("p1", army.map { it.unitId }, goal, true))
            army.forEach {
                assertIs<ActionResult.Accepted>(live.submitGroupMove(
                    MoveAction("go-" + it.unitId, "p1", it.unitId, goal, live.world, cohortEscort = true), group))
            }
            for (step in 0L..180) {
                live.advance(Step(step, 1.0, "sim-tick"))
                if (live.currentStepState.units.getValue("tank0").speed > 0.0 &&
                    live.currentStepState.units.getValue("tank0").position != army.first().position) break
            }
            val units = live.currentStepState.units
            assertNotEquals(army.first().position, units.getValue("tank0").position)
            saves.save(header) { StateWriter(this).apply { world = live.world }.writeEntities(live.currentStepState) }
            val result = saves.load(header.slotId, rules) {
                StateReader(this, input.map, input.unitDefinitions).apply { world = restored.world }
                    .readEntities(restored.currentStepState)
            }
            assertNotNull(result.value)
            val copy = restored.currentStepState.units
            assertEquals(units.keys.toList(), copy.keys.toList())
            for ((id, unit) in units) {
                val other = copy.getValue(id)
                assertNotSame(unit, other)
                assertEquals(unit.position, other.position)
                assertEquals(unit.heading.toRawBits(), other.heading.toRawBits())
                assertEquals(unit.speed.toRawBits(), other.speed.toRawBits())
                assertEquals(unit.pathPoints, other.pathPoints)
                assertEquals(unit.tasks, other.tasks)
                assertEquals(unit.combat, other.combat)
            }
        } finally { live.close(); restored.close() }
    }

    @Test fun restoredWorldKeepsFogAndCommittedClocksAndRejectsPartialSteps() {
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        val live = TacticalBattle.open(input)
        try {
            fun write() = saves.save(header.copy(stepIndex = live.stepIndex, simSeconds = live.simulationTime / 60)) {
                writeWorld(live)
            }
            repeat(10) { live.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            write()
            val loaded = saves.load(header.slotId, rules) { readWorld(input.map, input.unitDefinitions) }
            val restored = assertNotNull(loaded.value).context
            try {
                assertNotSame(live.world, restored.world)
                assertEquals(live.stepIndex, restored.stepIndex)
                assertEquals(live.simulationTime, restored.simulationTime)
                assertEquals(live.revision, restored.revision)
                assertEquals(live.nextObjectId, restored.nextObjectId)
                repeat(16) { index ->
                    for (player in input.players) {
                        val id = player.playerId
                        val a = live.knowledgeStores!!.getValue(id).snapshot(live.world)
                        val b = restored.knowledgeStores!!.getValue(id).snapshot(restored.world)
                        assertEquals(a.cells, b.cells)
                        assertEquals(a.revision, b.revision)
                        assertEquals(a.terrainRevision, b.terrainRevision)
                    }
                    val tick = Step(index.toLong() + 10, 1.0, "sim-tick")
                    assertEquals(live.advance(tick).units.map { it.position }, restored.advance(tick).units.map { it.position })
                }
            } finally { restored.close() }
            live.advanceInternal(Step(26, 1.0, "sim-tick")) {
                assertFailsWith<IllegalStateException> { live.atCheckpointBoundary { } }
            }
        } finally { live.close() }
    }

    @Test fun independentSeatsKeepProfileHistoryAndDecisionCadence() {
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        val live = TacticalBattle.open(input)
        try {
            for (p in input.players) live.registerAiController(live.world, p.playerId, BasicSkirmishAiController())
            repeat(121) { live.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            saves.save(header.copy(stepIndex = 120, simSeconds = live.simulationTime / 60)) { writeWorld(live) }
            val restored = assertNotNull(saves.load(header.slotId, rules) { readWorld(input.map, input.unitDefinitions) }.value).context
            try {
                for (step in 121L..300L) {
                    for (p in input.players) {
                        val a = assertIs<BasicSkirmishAiController>(live.aiControllerFor(live.world, p.playerId))
                        val b = assertIs<BasicSkirmishAiController>(restored.aiControllerFor(restored.world, p.playerId))
                        assertNotSame(a, b)
                        assertTrue(a.decisionHistory().isNotEmpty())
                        assertEquals(a.profile, b.profile)
                        if (step == 121L) with(b.decisionHistory().first()) {
                            assertFailsWith<UnsupportedOperationException> { (phases as MutableMap<*, *>).clear() }
                            for (items in listOf(reasons, candidates, actionIds)) {
                                assertFailsWith<UnsupportedOperationException> { (items as MutableList<*>).clear() }
                            }
                        }
                        assertEquals(a.decisionHistory(), b.decisionHistory(), "step $step")
                    }
                    val tick = Step(step, 1.0, "sim-tick")
                    assertEquals(live.advance(tick).units.map { it.position }, restored.advance(tick).units.map { it.position }, "step $step")
                }
            } finally { restored.close() }
        } finally { live.close() }
    }

    @Test fun exactSearchContinuesOnTheSameStepWithAContendedBudget() {
        val army = List(3) { UnitSpawn("tank$it", "p1", "c_tank", Position(310.0 + it * 68, 300.0), 0.0) }
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54), army,
            water = (0..49).map { 30 to it }.toSet()).copy(automaticVision = null)
        val live = SimulationContext(movePlanningBudgetPerStep = 64)
        assertIs<InitResult.Accepted>(live.initialize(input))
        try {
            for (unit in army) assertIs<ActionResult.Accepted>(live.submit(
                MoveAction("to-" + unit.unitId, "p1", unit.unitId, Position(950.0, 330.0), live.world)))
            repeat(3) { live.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            assertTrue(live.currentStepState.movePlanning.hasPendingPlayerOrders())
            saves.save(header.copy(stepIndex = 2, simSeconds = live.simulationTime / 60)) { writeWorld(live) }
            val restored = assertNotNull(saves.load(header.slotId, rules) { readWorld(input.map, input.unitDefinitions) }.value).context
            try {
                assertTrue(restored.currentStepState.movePlanning.hasPendingPlayerOrders())
                for (step in 3L..240L) {
                    val tick = Step(step, 1.0, "sim-tick")
                    assertEquals(live.advance(tick).units.map { it.position }, restored.advance(tick).units.map { it.position }, "step $step")
                    for (unit in army) assertEquals(live.units.getValue(unit.unitId).pathPoints,
                        restored.units.getValue(unit.unitId).pathPoints, "route at step $step")
                }
                assertNotEquals(army.first().position, restored.units.getValue("tank0").position)
            } finally { restored.close() }
        } finally { live.close() }
    }

    private class CounterSeat : CheckpointAiController {
        override val id = "counter"
        private lateinit var random: Random
        var count = 0
        override fun onMatchStart(context: AiMatchContext) { random = context.random }
        override fun onStep(observation: PlayerObservation, sink: AiCommandSink) { count += random.nextInt(1, 5) }
        override fun saveState() = byteArrayOf(count.toByte())
        override fun restoreState(bytes: ByteArray) { count = bytes.single().toInt() }
    }

    @Test fun pluginAndOpaqueLocalViewRestoreAfterDeferredSteps() {
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        val live = TacticalBattle.open(input)
        val plugin = CounterSeat()
        val view = byteArrayOf(0, -1, 4, 127)
        val listener = SoundListener(Position(170.0, 170.0), 200f)
        try {
            live.registerAiController(live.world, "p1", plugin)
            repeat(8) { live.advanceInternal(Step(it.toLong(), 1.0, "sim-tick"), materializeObservation = false) {} }
            val serial = live.consumeSounds(live.world, "p1", listener).serial
            saves.save(header.copy(stepIndex = 7, simSeconds = live.simulationTime / 60)) {
                writeWorld(live, ClientViewAttachment(view))
            }
            val other = CounterSeat()
            val loaded = assertNotNull(saves.load(header.slotId, rules) {
                readWorld(input.map, input.unitDefinitions) { if (it == other.id) other else null }
            }.value)
            val ctx = loaded.context
            try {
                assertContentEquals(view, loaded.attachment?.bytes)
                assertEquals(serial, ctx.consumeSounds(ctx.world, "p1", listener).serial)
                assertSame(other, ctx.aiControllerFor(ctx.world, "p1"))
                assertTrue(plugin.count > 0)
                assertEquals(plugin.count, other.count)
                for (step in 8L..40) {
                    val tick = Step(step, 1.0, "sim-tick")
                    live.advance(tick)
                    ctx.advance(tick)
                    assertEquals(plugin.count, other.count)
                    assertEquals(live.consumeSounds(live.world, "p1", listener).serial,
                        ctx.consumeSounds(ctx.world, "p1", listener).serial)
                }
            } finally { ctx.close() }
        } finally { live.close() }
    }

    @Test fun fullMapWidthAndOrderedSpawnMetadataArePartOfMapIdentity() {
        val original = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        saves.save(header) { writeScenario(original) }
        val changed = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54), water = setOf(63 to 63))
        assertNull(saves.load(header.slotId, rules) { readScenario(changed.map, original.unitDefinitions) }.value)
        val starts = listOf(
            MapStartingUnit("commandCenter", "0", 8, 8, 170.0, 170.0),
            MapStartingUnit("commandCenter", "0", 9, 9, 190.0, 190.0),
        )
        fun map(disabled: Boolean, seats: List<MapStartingUnit>) = with(original.map) {
            MapDefinition(widthTiles, heightTiles, tileWidth, tileHeight, tileSets, groundGids, blocking,
                startingUnits = seats, mapProperties = mapOf("disableAi" to disabled.toString()))
        }
        saves.save(header.copy(slotId = "slot-3")) { writeScenario(original.copy(map = map(false, starts))) }
        for (other in listOf(map(true, starts), map(false, starts.reversed()))) {
            assertNull(saves.load("slot-3", rules) { readScenario(other, original.unitDefinitions) }.value)
        }
    }

    @Test fun localHostRestoresPendingDeploymentsOnceOnTheNewCapability() {
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        val live = OfflineSandboxHost(input, deploymentEnabled = true, generation = 5)
        try {
            val world = live.context.world
            val oldRequest = SandboxCommandRequest(1L, world, 5L, "/credits p1 +100")
            assertEquals(SandboxCommandStatus.QUEUED, live.submit(oldRequest).status)
            live.advance(Step(0, 1.0, "sim-tick"))
            assertEquals(SandboxCommandStatus.APPLIED, live.receipt(1L)?.status)
            val pending = SandboxCommandRequest(2L, world, 5L, "/credits p1 +30")
            assertEquals(SandboxCommandStatus.QUEUED, live.submit(pending).status)
            saves.save(header.copy(stepIndex = 0, simSeconds = 1.0 / 60)) { writeWorld(live.context, host = live) }
            val match = assertNotNull(saves.load(header.slotId, rules) { readWorld(input.map, input.unitDefinitions) }.value)
            val restored = assertNotNull(match.host)
            try {
                assertSame(match.context, restored.context)
                assertEquals(1L, match.nextStep)
                assertEquals(2L, restored.highestRequestSequence)
                assertEquals("stale-world", restored.submit(oldRequest).code)
                val bound = restored.context.world
                assertEquals(SandboxCommandStatus.APPLIED, restored.submit(oldRequest.copy(world = bound)).status)
                assertEquals(pending.copy(world = bound), restored.queuedRequests.single())
                val tick = Step(match.nextStep, 1.0, "sim-tick")
                live.advance(tick)
                restored.advance(tick)
                assertEquals(live.context.productionLedger!!.balances, restored.context.productionLedger!!.balances)
                assertTrue(restored.queuedRequests.isEmpty())
                assertEquals(SandboxCommandStatus.APPLIED, restored.receipt(2L)?.status)
            } finally { restored.close() }
        } finally { live.close() }
    }

    @Test fun suspendedRouteKeepsTheFactoryExclusionViewByIdentity() {
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        val base = PlanningTerrain.fromNoFog(input.map, MovementType.LAND)
        val cells = setOf(20 to 20, 20 to 21)
        val child = base.withBuildingsCached(cells)
        assertNotSame(base, child)
        saves.save(header) {
            with(StateWriter(this)) {
                planning(child)
                planning(base)
                writeExclusions()
            }
        }
        val pair = assertNotNull(saves.load(header.slotId, rules) {
            with(StateReader(this, input.map, input.unitDefinitions)) {
                val route = planning()
                val ground = planning()
                readExclusions()
                route to ground.withBuildingsCached(cells)
            }
        }.value)
        assertSame(pair.first, pair.second)
    }


    @Test fun resumedBatchCannotBeMutatedViaReceiptsOrRequeuedRequests() {
        val input = TacticalBattle.scenario(64, 64, listOf(8 to 8, 54 to 54))
        OfflineSandboxHost(input, deploymentEnabled = true).use { live ->
            live.advance(Step(0, 1.0, "sim-tick"))
            val spawn = SandboxCommand.Spawn("c_tank", Position(500.0, 520.0), "p1")
            val batch = SandboxCommand.SpawnBatch(listOf(SandboxCommand.Deployment("lead", spawn)))
            val request = SandboxCommandRequest(1L, live.context.world, live.generation, batch)
            assertEquals(SandboxCommandStatus.QUEUED, live.submit(request).status)
            saves.save(header.copy(stepIndex = 0, simSeconds = 1.0 / 60)) { writeWorld(live.context, host = live) }
        }
        val loaded = saves.load(header.slotId, rules) { readWorld(input.map, input.unitDefinitions) }
        assertNotNull(loaded.value?.host).use { host ->
            val receipt = assertNotNull(host.receipt(1L))
            val pending = assertNotNull(host.queuedRequests.single().batch)
            for (batch in listOf(pending, assertIs<SandboxCommand.SpawnBatch>(receipt.command))) {
                assertFailsWith<UnsupportedOperationException> { (batch.entries as MutableList<*>).clear() }
            }
            for (ids in listOf(receipt.generated, receipt.projectileIds)) {
                assertFailsWith<UnsupportedOperationException> { (ids as MutableMap<*, *>).clear() }
            }
            host.advance(Step(1, 1.0, "sim-tick"))
            assertEquals(SandboxCommandStatus.APPLIED, host.receipt(1L)?.status)
            assertTrue("lead" in host.receipt(1L)!!.generated)
        }
    }
}
