package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.FlowDirCodec
import com.rustedwarfare.reforge.core.navigation.ChunkedField
import com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class CheckpointContinuityTest {
    @TempDir lateinit var directory: Path

    private val saves get() = MatchSaveRepository(directory)
    private val header = SaveSlotHeader("slot-1", SaveMatchMode.SKIRMISH, "strait", "Strait", 1238,
        1239.0 / 60, "7", 1800000000000L, "v1.2.3", "a".repeat(64), listOf("base"))
    private val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == header.mapId }

    private fun sea(): Scenario = with(EngP025009MaritimeTestSupport) {
        val seats = listOf(142 to 64, 6 to 38, 6 to 10, 6 to 64, 142 to 10, 142 to 38, 58 to 12)
        val players = seats.indices.map { Player("p${it+1}", PlayerControl.AI, if (it in setOf(0, 4, 6)) "east" else "west") }
        val units = listOf(0, 4, 6, 1, 2, 3, 5).flatMap { i ->
            seatUnits(players[i].playerId, seats[i].first, seats[i].second)
        } + UnitSpawn("escort", "p1", "gunBoat", tileCenter(102, 58), 180.0)
        buildScenario("strait", buildShoreToShore7pStyleMap(), players, units)
    }

    private fun start(input: Scenario): SimulationContext {
        val ctx = TacticalBattle.open(input)
        for (player in input.players) {
            val level = when (player.playerId) {
                "p1" -> BasicAiDifficulty.HARD
                "p2", "p3", "p4" -> BasicAiDifficulty.EASY
                else -> BasicAiDifficulty.NORMAL
            }
            ctx.registerAiController(ctx.world, player.playerId, BasicSkirmishAiController(level))
        }
        return ctx
    }

    private fun hash(ctx: SimulationContext, encode: StateWriter.() -> Unit): String {
        return java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(encoded(ctx, encode)))
    }

    private fun encoded(ctx: SimulationContext, encode: StateWriter.() -> Unit): ByteArray {
        val sink = ByteArrayOutputStream()
        StateWriter(CheckpointWriter(DataOutputStream(sink)), ctx.currentScenario!!.unitDefinitions).apply {
            world = ctx.world
            encode()
        }
        return sink.toByteArray()
    }

    internal fun sample(ctx: SimulationContext, step: Long): Map<String, String> {
        return domains(ctx, ctx.advance(Step(step, 1.0, "sim-tick")))
    }

    internal fun domains(ctx: SimulationContext, frame: Observation): Map<String, String> {
        val trace = ctx.drainStepDiagnostics(ctx.world)
        val actions = trace.submissions
        val state = ctx.currentStepState
        val sample = linkedMapOf<String, String>()
        sample["poses"] = hash(ctx) {
            for (u in state.units.values) {
                stream.string(u.unitId)
                writePosition(u.position)
                stream.double(u.heading)
                stream.double(u.speed)
            }
        }
        sample["buckets"] = hash(ctx) {
            stream.list(trace.buckets) { bucket -> int(bucket.capacity); list(bucket.keys) { long(it) } }
            stream.list(trace.slots) { string(it) }
        }
        sample["world"] = hash(ctx) { writeEntities(state); writePublication(state) }
        sample["vision"] = hash(ctx) {
            for (seat in ctx.currentScenario!!.players) stream.long(ctx.visionSnapshot(world, seat.playerId).epoch)
        }
        sample["knowledge"] = hash(ctx) { writeSight(ctx) }
        sample["economy"] = hash(ctx) { writeLedger(state) }
        sample["timeline"] = hash(ctx) { writeMatchTimeline(state.matchTimeline) }
        sample["missions"] = hash(ctx) {
            writeCohortMissionRegistry(state.cohortMissions)
            frame.cohortMissionEvents.forEach { writeCohortMissionEvent(it) }
        }
        sample["actions"] = hash(ctx) {
            for (item in actions) {
                writeAction(item.action)
                optional(item.group) { group(it) }
                writeActionResult(item.result)
            }
        }
        sample["random"] = hash(ctx) { ctx.aiSession.seatRandom.values.forEach { it.writeTo(stream) } }
        sample["strategy"] = hash(ctx) { writeSeats(ctx.aiSession) }
        return sample
    }

    private fun restore(input: Scenario, threads: Int, slot: String = header.slotId): SimulationContext {
        val loaded = saves.load(slot, rules) {
            try {
                readWorld(input.map, input.unitDefinitions, KinematicsExperimentConfig(avoidanceThreads = threads))
            } catch (e: Exception) { throw AssertionError(e) }
        }
        return assertNotNull(loaded.value, loaded.status.toString()).context
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val run = CheckpointContinuityTest()
            run.directory = java.nio.file.Paths.get(args[0])
            if (args[1] == "publication") {
                PublicationWindowTest().writeWindows(run.directory)
                return
            }
            val simulation = when (args[1]) {
                "bridge" -> run.bridgeCut()
                "fields" -> run.fieldsCut()
                else -> run.seaCut()
            }
            try {
                run.saves.save(run.header.copy(stepIndex = simulation.stepIndex, simSeconds = simulation.simulationTime / 60)) { writeWorld(simulation) }
            } finally { simulation.close() }
        }
    }

    internal fun writeFromSeparateProcess(mode: String = "sea") {
        val home = java.io.File(System.getProperty("java.home"), "bin")
        val executable = home.resolve(if (java.io.File.separatorChar == '/') "java" else "java.exe")
        val classpath = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<java.net.URLClassLoader>().flatMap { it.urLs.asSequence() }
            .filter { it.protocol == "file" }.map { java.io.File(it.toURI()).path }.distinct().toList()
            .joinToString(java.io.File.pathSeparator).ifBlank { System.getProperty("java.class.path") }
        val output = directory.resolve("worker.log").toFile()
        val process = ProcessBuilder(executable.absolutePath, "-Xmx768m", "-XX:ActiveProcessorCount=4", "-cp", classpath,
            javaClass.name, directory.toString(), mode).redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue(process.waitFor(180, java.util.concurrent.TimeUnit.SECONDS), "checkpoint worker timed out")
            assertEquals(0, process.exitValue(), output.readText().takeLast(2200))
        } finally {
            if (process.isAlive) {
                process.destroy()
                process.waitFor()
            }
        }
    }

    @Test fun heapLengthIsCheckedBeforeAllocationOrReadingTheFirstNode() {
        val map = bridge().map
        for ((capacity, size) in listOf(1 to 2, -1 to 0, 128 to -1, Int.MAX_VALUE to 0, 4_194_304 to 0)) {
            val bytes = java.nio.ByteBuffer.allocate(8).putInt(capacity).putInt(size).array()
            val reader = CheckpointReader(java.io.DataInputStream(bytes.inputStream()))
            assertFailsWith<IllegalArgumentException> { StateReader(reader, map, emptyMap()).readWavefrontHeap(4) }
        }
        for (index in listOf(-1, 4)) {
            val bytes = java.nio.ByteBuffer.allocate(16).putInt(16).putInt(1).putFloat(1f).putInt(index).array()
            val reader = CheckpointReader(java.io.DataInputStream(bytes.inputStream()))
            assertFailsWith<IllegalArgumentException> { StateReader(reader, map, emptyMap()).readWavefrontHeap(4) }
        }
    }

    private fun fieldsCut(): SimulationContext = bridgeCut().also { ctx ->
        val map = ctx.currentScenario!!.map
        val w = map.widthTiles
        val h = map.heightTiles
        val grid = PlanningTerrain(w, h, map.tileWidth, map.tileHeight, BooleanArray(w * h))
        val cache = ctx.currentStepState.flowFields.fields
        for (column in 1..2) {
            val key = ChunkedFlowFieldAdapter.FieldKey("p1", MovementType.LAND, 1, column, 1, false)
            val goal = Position((column + 0.5) * map.tileWidth, 1.5 * map.tileHeight)
            val field = ChunkedField.create(key, w, h, map.tileWidth, map.tileHeight, (w + 15) / 16,
                (h + 15) / 16, 1, 2, grid, goal, goal, false, ctx.stepIndex)
            assertNull(cache.put(key, field))
            field.pushHeap(w + column, 0f)
            field.liveHeap.keys[100] = 91f
            field.liveHeap.cells[100] = 42
            field.ensureShadowBuffers()
            field.shadowCost[3] = 15.5f
            field.shadowCost.putPacked(3, FlowDirCodec.encode(-0f, 1f))
            field.pushShadowHeap(3, 15.5f)
            field.reusedMask[7] = true
            if (column == 2) {
                field.shadowActive = true
                field.hasReusedMask = true
                field.congestionPenalty[5] = 7
                field.addActiveCongestionCell(5)
                field.activeCongestionCells[7] = 11
                field.anyCongestionActive = true
            }
        }
    }

    @Test fun activeAndDormantFieldsCrossProcessesWithoutReplayingScratchCapacity() {
        writeFromSeparateProcess("fields")
        val live = fieldsCut()
        try {
            val copy = restore(bridge(), 1)
            try {
                val (idle, active) = copy.currentStepState.flowFields.fields.values.toList().takeLast(2)
                assertFalse(idle.shadowActive)
                assertNull(idle.shadowHeap)
                assertTrue(idle.shadowCost.isEmpty() && idle.shadowCost.pages.all { it == null })
                assertTrue(idle.cost.pages.all { it?.reusedBits == null } && idle.congestionPenalty.toList().all { it == 0.toShort() })
                assertEquals(0, idle.activeCongestionCount)
                assertTrue(active.hasReusedMask && active.reusedMask[7])
                assertEquals(7.toShort(), active.congestionPenalty[5])
                assertEquals(1, active.activeCongestionCount)
                assertEquals(5, active.activeCongestionCells[0])
                assertTrue(active.activeCongestionCells.drop(1).all { it == 0 })
                assertEquals(1, active.liveHeap.size)
                assertTrue(active.liveHeap.keys.drop(1).all { it == 0f })
                assertTrue(active.liveHeap.cells.drop(1).all { it == 0 })
                assertTrue(active.shadowActive)
                assertEquals(15.5f, active.peekShadowHeapKey())
                assertEquals(15.5f, active.shadowCost[3])
                assertEquals(0f.toRawBits(), active.shadowCost.x[3].toRawBits())
                assertEquals(1f, active.shadowCost.y[3])
                assertRoutes(routes(live), routes(copy), "restored field")
                for (ctx in listOf(live, copy)) ctx.enableStepDiagnostics(ctx.world)
                for (step in 181L..212) {
                    assertEquals(advanceBridge(live, step), advanceBridge(copy, step), "step $step")
                }
                idle.ensureShadowBuffers()
                assertTrue(idle.shadowCost.all { it == ChunkedFlowFieldAdapter.INF_COST_F })
                assertEquals(0, idle.shadowHeapSize)
                idle.pushShadowHeap(2, 0.5f)
                assertEquals(2, idle.popShadowHeapCell())
                for (cell in 1..32) active.pushHeap(cell, cell.toFloat())
                assertEquals(active.width + 2, active.popHeapCell())
                for (cell in 1..32) assertEquals(cell, active.popHeapCell())
            } finally { copy.close() }
        } finally { live.close() }
    }

    private fun seaCut(): SimulationContext {
        val live = start(sea())
        try {
            for (step in 0L..1238) {
                if (step == 1190L) assertIs<ActionResult.Accepted>(live.submit(
                    MoveAction("cross", "p1", "escort", Position(910.0, 1110.0), live.world)))
                live.advance(Step(step, 1.0, "sim-tick"))
            }
            assertTrue(live.units.values.any { it.definition.building != null && it.constructionProgress < 1f }, "construction")
            assertTrue(live.units.getValue("escort").speed > 0, "ship")
            return live
        } catch (failure: Throwable) {
            live.close()
            throw failure
        }
    }

    @Test fun sevenSeatsAtSeaStayInLockstepAcrossWorkerCounts() {
        val input = sea()
        writeFromSeparateProcess()
        val live = seaCut()
        val expected = mutableListOf<Map<String, String>>()
        val planned = routes(live)
        val epochs = input.players.map { live.visionSnapshot(live.world, it.playerId).epoch }
        assertTrue(epochs.distinct().size > 1)
        try {
            live.enableStepDiagnostics(live.world)
            for (step in 1239L..1799) {
                expected += sample(live, step) + ("navigation" to navigationHash(live))
                assertEquals(0, live.sampleKinematicsSafetyMetrics().terrainPenetrationCount, "baseline $step")
            }
        } finally { live.close() }
        writeTrace("checkpoint", expected)
        for (threads in listOf(1, 4, 8)) {
            val ctx = restore(input, threads)
            try {
                assertEquals(threads, ctx.effectiveAvoidanceThreads)
                assertRoutes(planned, routes(ctx), "sea navigation snapshot")
                assertEquals(epochs, input.players.map { ctx.visionSnapshot(ctx.world, it.playerId).epoch })
                ctx.enableStepDiagnostics(ctx.world)
                for ((i, row) in expected.withIndex()) {
                    val step = 1239L + i
                    val actual = sample(ctx, step) + ("navigation" to navigationHash(ctx))
                    for ((domain, digest) in row) assertEquals(digest, actual[domain], "$threads threads, step $step, $domain")
                    assertEquals(0, ctx.sampleKinematicsSafetyMetrics().terrainPenetrationCount, "restored $step")
                }
            } finally { ctx.close() }
        }
    }

    private fun bridge(): Scenario {
        val river = (0..79).filter { it !in 37..42 }.flatMap { y -> (45..49).map { x -> x to y } }.toSet()
        val army = buildList {
            for (i in 0..8) add(UnitSpawn("column$i", "p1", if (i % 3 == 0) "builder" else "c_tank",
                Position(340.0 + (i % 3) * 55, 680.0 + i / 3 * 110), 0.0))
            for (i in 0..2) add(UnitSpawn("guard$i", "p1", "c_tank", Position(250.0 + 55 * i, 370.0), 0.0))
            for (i in 0..3) add(UnitSpawn("reserve$i", "p1", "c_tank", Position(830.0, 400.0 + i * 40), 0.0))
            add(UnitSpawn("scout", "p1", "c_tank", Position(670.0, 1350.0), 180.0))
            add(UnitSpawn("outpost", "p2", "landFactory", Position(810.0, 1350.0), 0.0))
            add(UnitSpawn("builder2", "p2", "builder", Position(1590.0, 210.0), 0.0))
            add(UnitSpawn("builder3", "p3", "builder", Position(1590.0, 1390.0), 0.0))
        }
        val input = TacticalBattle.scenario(96, 80, listOf(8 to 8, 84 to 10, 84 to 69), army, river)
        return input.copy(automaticVision = input.automaticVision!!.copy(retention = TerrainRetention.MEMORY),
            players = input.players.map { if (it.playerId == "p1") it.copy(control = PlayerControl.LOCAL) else it })
    }

    private fun sectors(ctx: SimulationContext): TacticalSectorMap {
        val controller = ctx.aiControllerFor(ctx.world, "p2") as BasicSkirmishAiController
        return (controller.tacticalModule as AiTacticalSquadCoordinator).sectors
    }

    private fun bridgeCut(): SimulationContext {
        val ctx = SimulationContext(movePlanningBudgetPerStep = 64)
        assertIs<InitResult.Accepted>(ctx.initialize(bridge()))
        try {
            for ((seat, style) in mapOf("p2" to AiPersonality.AGGRESSIVE, "p3" to AiPersonality.ECONOMIC)) {
                ctx.registerAiController(ctx.world, seat, BasicSkirmishAiController(BasicAiProfile.forMatch(BasicAiDifficulty.HARD, style)))
            }
            fun batch(actions: List<Action>) {
                ctx.submitCohortBatch(actions).forEach { assertIs<ActionResult.Accepted>(it, it.toString()) }
            }
            val stations = listOf(Position(355.0, 375.0), Position(750.0, 375.0), Position(650.0, 510.0))
            stations.forEachIndexed { leg, goal ->
                batch((0..2).map { PatrolAction("guard-$it-$leg", "p1", "guard$it", goal, leg > 0, ctx.world) })
            }
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("scout-away", "p1", "scout", Position(200.0, 1350.0), ctx.world)))
            for (step in 0L..180) {
                if (step == 176L) {
                    for ((i, tier) in RallyThresholdTier.entries.withIndex()) {
                        val ids = (i * 3..i * 3 + 2).map { "column$it" }
                        val goal = Position(1320.0, 660.0 + i * 100)
                        batch(ids.map { MoveAction("approach-$it", "p1", it, goal, ctx.world, cohortEscort = true) })
                        batch(ids.map { RallyWaitAction("rally-$it", "p1", it, goal, tier, world = ctx.world, append = true) })
                    }
                    assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("train", "p1", "p1-cc", "builder", "b".repeat(32), ctx.world)))
                    assertIs<ActionResult.Accepted>(ctx.submit(PlaceBlueprintAction("site", "p1",
                        listOf(BlueprintPlacementRequest("landFactory", Position(250.0, 1170.0))), ctx.world)))
                }
                if (step == 180L) for (i in 0..3) assertIs<ActionResult.Accepted>(ctx.submit(
                    MoveAction("reinforce$i", "p1", "reserve$i", Position(1210.0, 410.0 + i * 40), ctx.world)))
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            val state = ctx.currentStepState
            val missions = state.cohortMissions.missions.values
            val tiers = missions.filter { it.kind == CohortMissionKind.RALLY_WAIT }.map { it.rallyTier }.toSet()
            val patrol = missions.single { it.kind == CohortMissionKind.PATROL }
            val coverage = mapOf(
                "rallies" to (tiers == RallyThresholdTier.entries.toSet()),
                "arrival" to (patrol.activeLapArrivalsByLegId.isNotEmpty() && patrol.patrolLegs.size == 3),
                "site" to !state.blueprintPool.isEmpty(),
                "training" to state.productionLedger!!.queue("p1-cc").isNotEmpty(),
                "search" to state.movePlanning.hasPendingPlayerOrders(),
                "ghost" to state.fogBuildingGhosts.forViewer("p1").any { it.buildingUnitId == "outpost" },
            )
            assertTrue(coverage.values.all { it }, coverage.toString())
            sectors(ctx).recordSetback(Position(1050.0, 730.0))
            return ctx
        } catch (failure: Throwable) {
            ctx.close()
            throw failure
        }
    }

    private fun advanceBridge(ctx: SimulationContext, step: Long): Map<String, String> {
        if (step == 205L) assertIs<ActionResult.Accepted>(ctx.submit(
            MoveAction("return", "p1", "scout", Position(650.0, 1250.0), ctx.world)))
        return sample(ctx, step) + ("navigation" to navigationHash(ctx))
    }

    @Test fun bridgeReinforcementsPreserveMissionsAndRejectMissingState() {
        writeFromSeparateProcess("bridge")
        val input = bridge()
        val live = bridgeCut()
        val planned = routes(live)
        val expected = try {
            live.enableStepDiagnostics(live.world)
            (181L..520).map { advanceBridge(live, it) }
        } finally { live.close() }
        val cases = listOf("clean", "strategy", "random", "missions", "timeline")
        for (fault in cases) {
            val slot = if (fault == "clean") header.slotId else "slot-2"
            if (fault != "clean") {
                val ctx = restore(input, 1)
                try {
                    when (fault) {
                        "strategy" -> sectors(ctx).resistance.fill(0.0)
                        "random" -> ctx.aiSession.seatRandom.getValue("p2").nextInt()
                        "missions" -> ctx.currentStepState.cohortMissions.missions.values
                            .single { it.kind == CohortMissionKind.PATROL }.activeLapArrivalsByLegId.clear()
                        "timeline" -> ctx.currentStepState.matchTimeline!!.cumulativeKillValueCredits[0] += 777L
                    }
                    saves.save(header.copy(slotId = slot, stepIndex = ctx.stepIndex, simSeconds = ctx.simulationTime / 60)) {
                        writeWorld(ctx)
                    }
                } finally { ctx.close() }
            }
            val ctx = restore(input, 1, slot)
            try {
                assertRoutes(planned, routes(ctx), "bridge navigation snapshot")
                val view = ctx.observePlayer(ctx.world, "p1")
                val chain = view.constructionBlueprints.first().upgradeChainFromRoot
                val footprint = view.fogBuildingGhosts.first { it.buildingUnitId == "outpost" }.footprintCells
                for (values in listOf(chain, footprint)) {
                    assertFailsWith<UnsupportedOperationException> { (values as MutableList<*>).clear() }
                }
                ctx.enableStepDiagnostics(ctx.world)
                var divergence: Pair<Long, String>? = null
                for ((i, row) in expected.withIndex()) {
                    val step = 181L + i
                    val actual = advanceBridge(ctx, step)
                    val domain = row.keys.firstOrNull { actual[it] != row[it] } ?: continue
                    divergence = step to domain
                    break
                }
                assertEquals(if (fault == "clean") null else 181L to fault, divergence, fault)
            } finally { ctx.close() }
        }
    }

    @Test fun haltedAttackReassignsAScoutAndExpiresHiddenContactsAfterResume() {
        val units = listOf(UnitSpawn("scout", "p2", "c_tank", Position(2020.0, 830.0), 180.0))
        val input = TacticalBattle.scenario(128, 80, listOf(10 to 40, 110 to 40), units)
        val live = TacticalBattle.open(input)
        try {
            val ai = BasicSkirmishAiController(BasicAiDifficulty.HARD)
            live.registerAiController(live.world, "p2", ai)
            val tactics = ai.tacticalModule as AiTacticalSquadCoordinator
            for (step in 0L..1200) live.advance(Step(step, 1.0, "sim-tick"))
            // Recreate a stalled wave just before the next tactical decision.
            val front = BlockedApproach(Position(2210.0, 810.0), Position(1170.0, 810.0), Position(210.0, 810.0))
            val grid = tactics.sectors
            grid.recordSetback(front.point)
            val tracker = tactics.routes.waves
            tracker.blocked[grid.index(front.point)] = front
            tracker.pendingRecon = front
            val old = RememberedEnemyContact(551L, Position(170.0, 110.0), false, 500.0, 5L, "p1")
            tactics.intelTracker.rememberedContacts[old.bucketKey] = old
            saves.save(header.copy(stepIndex = 1200, simSeconds = live.simulationTime / 60)) { writeWorld(live) }
            val ctx = restore(input, 1)
            try {
                val copy = ctx.aiControllerFor(ctx.world, "p2") as BasicSkirmishAiController
                val restored = copy.tacticalModule as AiTacticalSquadCoordinator
                assertEquals(front, restored.routes.waves.pendingRecon)
                assertEquals(5L, restored.intelTracker.rememberedContacts.getValue(551L).lastSeenStep)
                live.enableStepDiagnostics(live.world)
                ctx.enableStepDiagnostics(ctx.world)
                for (step in 1201L..1310) assertEquals(sample(live, step), sample(ctx, step), "step $step")
                assertNull(restored.routes.waves.pendingRecon)
                assertTrue(copy.decisionHistory().any { DecisionReason.SCOUT_FLANK in it.reasons && it.accepted > 0 })
                assertFalse(551L in restored.intelTracker.rememberedContacts)
            } finally { ctx.close() }
        } finally { live.close() }
    }

    private fun assertRoutes(expected: ByteArray, actual: ByteArray, label: String) {
        val size = minOf(expected.size, actual.size)
        val diff = (0 until size).firstOrNull { expected[it] != actual[it] }
        assertNull(diff, "$label first differing byte")
        assertEquals(expected.size, actual.size, "$label length")
    }

    private fun navigationHash(ctx: SimulationContext): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val sink = java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest)
        DataOutputStream(sink.buffered()).use {
            StateWriter(CheckpointWriter(it), ctx.currentScenario!!.unitDefinitions).apply {
                world = ctx.world
                routeSnapshot(ctx)
            }
        }
        return java.util.Base64.getEncoder().encodeToString(digest.digest())
    }

    private fun routes(ctx: SimulationContext) = encoded(ctx) { routeSnapshot(ctx) }

    private fun StateWriter.routeSnapshot(ctx: SimulationContext) {
        writeNavigation(ctx.currentStepState)
        writeExclusions()
        writeSurvey(ctx.currentStepState.driverPassages)
    }
}
