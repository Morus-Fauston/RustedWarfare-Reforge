package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.ai.example.ScoutAndAdvanceController
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class SkirmishSeriesTest {
    @TempDir lateinit var root: Path

    @Test
    fun twoMapsTwoSeedsAndTwoPolicyPairsProduceRawSeatRecords() {
        val reports = export(root, listOf(11, 17), 450, "a".repeat(40))
        assertEquals(4, reports.size)
        assertEquals(2, reports.map { it.manifest.scenarioId }.distinct().size)
        assertEquals(2, reports.map { it.manifest.scenarioSha256 }.distinct().size)
        for (report in reports) {
            assertEquals(ResearchStateHash.RESEARCH_ENGINE_VERSION, report.manifest.engineVersion)
            assertEquals("a".repeat(40), report.manifest.gitSha)
            assertEquals(4, report.matches.size)
            for ((a, b) in report.matches.chunked(2)) {
                assertEquals(a.seatOneAgentId, b.seatTwoAgentId)
                assertEquals(b.seatOneAgentId, a.seatTwoAgentId)
                assertEquals(a.scenarioSha256, b.scenarioSha256)
                assertEquals(a.seatStats.first().setup, b.seatStats.last().setup)
                for (m in listOf(a, b)) for (seat in m.seatStats) {
                    assertTrue(seat.income > 0 && seat.fielded >= 2)
                    assertTrue(seat.engaged in 0..seat.fielded)
                    assertTrue(seat.decisionNs.isNotEmpty())
                    assertTrue(seat.decisionNs.all { (step, ns) -> step in 0 until m.stepsPlayed && ns >= 0 })
                }
            }
            assertTrue(report.toMatchesCsv().contains("seat1_stats,seat2_stats"))
        }
        assertEquals(setOf("BALANCED", "AGGRESSIVE", "DEFENSIVE"),
            reports.flatMap { it.matches }.flatMap { it.seatStats }.map { it.setup.personality }.toSet())
        assertFailsWith<IllegalArgumentException> { export(root, listOf(11), 10, "unknown") }
    }

    @Test
    fun independentControllerHasItsOwnScheduleAndCannotChangeThePairIdentity() {
        val scenarios = EngP027008TrackBTournamentAndSearchTest()
        val map = mapOf("plain" to { seed: Int -> scenarios.buildSymmetricSkirmishScenario(seed).copy(scenarioId = "plain") })
        val agents = listOf(TournamentAgent("scout") { ScoutAndAdvanceController() }, agent("standard"))
        val config = TournamentConfig("test", "plain", listOf(73), 130, gitSha = "b".repeat(40))
        val matches = TournamentRunner.runPairedMaps(agents, map, config).single().matches
        assertEquals(listOf(1, 61, 121), matches.first().seatStats.first().decisionNs.keys.toList())
        assertEquals("scout-and-advance", matches.last().seatStats.last().setup.controller)
        assertFailsWith<IllegalArgumentException> {
            TournamentRunner.runPairedMaps(agents, map, config.copy(seeds = listOf(73, 73)))
        }
    }

    @Test
    fun cutoffPreservesRawDrawEvenWithUnequalSurvivingValues() {
        val fixture = EngP027008TrackBTournamentAndSearchTest()
        val map = mapOf("plain" to { seed: Int ->
            fixture.buildSymmetricSkirmishScenario(seed).copy(
                scenarioId = "plain",
                players = listOf("p1", "p2").map {
                    Player(it, PlayerControl.AI)
                },
                economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 6000L)),
            )
        })
        val config = TournamentConfig("cutoff", "plain", listOf(11), 1, gitSha = "c".repeat(40))
        val pair = listOf(agent("steady"), agent("active", AiPersonality.AGGRESSIVE))
        val paired = TournamentRunner.runPairedMaps(pair, map, config).single()
        val measured = TournamentRunner.runRoundRobin(pair, map.getValue("plain"), config.copy(measureSeats = true))
        for (m in paired.matches + measured.matches) {
            assertTrue(m.seatTwoSurvivingValue > m.seatOneSurvivingValue * 1.05)
            assertNull(m.winnerAgentId)
            assertEquals("step-limit-draw", m.terminationReason)
        }
    }

    @Test
    fun refuseDisabledAiOrExtraParticipants() {
        val scene = EngP027008TrackBTournamentAndSearchTest().buildSymmetricSkirmishScenario(11).copy(scenarioId = "plain")
        val disabled = MapDefinition(
            widthTiles = 48, heightTiles = 36, tileWidth = 20, tileHeight = 20, tileSets = emptyList(),
            groundGids = IntArray(48 * 36) { 1 }, blocking = BlockingGrid(48, 36, BooleanArray(48 * 36)),
            mapProperties = mapOf("disableAi" to "true"),
        )
        val agents = listOf(agent("steady"), agent("active", AiPersonality.AGGRESSIVE))
        val config = TournamentConfig("validation", "plain", listOf(11), 2, gitSha = "c".repeat(40), measureSeats = true)
        for (bad in listOf(scene.copy(map = disabled), scene.copy(players = scene.players + Player("other", PlayerControl.LOCAL)))) {
            assertFailsWith<IllegalArgumentException> { TournamentRunner.runRoundRobin(agents, { bad }, config) }
        }
    }

    @Test
    fun replacingAnUnarmedBuildersOrderCountsOnceAndQueuedSuccessorsDoNot() {
        val fixture = EngP027008TrackBTournamentAndSearchTest()
        val builder = TournamentAgent("builder") {
            object : AiController {
                override val id = "orders"
                var tick = 0
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                    val unit = observation.units.single { it.ownerPlayerId == sink.playerId && it.unitId.endsWith("-b1") }
                    fun move(offset: Double, append: Boolean = false) {
                        assertIs<ActionResult.Accepted>(sink.submitGroupMove(listOf(unit.unitId),
                            Position(unit.position.x, unit.position.y + offset), append = append).single())
                    }
                    when (tick++) {
                        0 -> move(190.0)
                        1 -> { move(45.0); move(150.0, append = true) }
                    }
                }
            }
        }
        val config = TournamentConfig("orders", "plain", listOf(11), 240, gitSha = "d".repeat(40))
        val pair = listOf(builder, TournamentAgent("idle") { NoOpAiController })
        val matches = TournamentRunner.runPairedMaps(pair, mapOf("plain" to { seed ->
            fixture.buildSymmetricSkirmishScenario(seed).copy(scenarioId = "plain")
        }), config).single().matches
        for ((index, match) in matches.withIndex()) {
            assertEquals(1, match.seatStats[index].reorders)
            assertEquals(2, match.seatStats[index].fielded)
            assertEquals(0, match.seatStats[1 - index].reorders)
        }
    }

    companion object {
        private fun agent(id: String, style: AiPersonality = AiPersonality.BALANCED, squads: Boolean = true) =
            TournamentAgent(id) { BasicAiControllerFactory.create(BasicAiDifficulty.NORMAL, style, squads) }

        private fun export(root: Path, seeds: List<Int>, steps: Int, sha: String): List<TournamentReport> {
            val fixture = EngP027008TrackBTournamentAndSearchTest()
            val maps: Map<String, (Int) -> Scenario> = listOf("plain", "pass").associateWith { id ->
                { seed: Int ->
                    val base = fixture.buildSymmetricSkirmishScenario(seed)
                    val map = if (id == "plain") base.map else MapDefinition(
                        widthTiles = 48, heightTiles = 36, tileWidth = 20, tileHeight = 20, tileSets = emptyList(),
                        groundGids = IntArray(48 * 36) { 1 },
                        blocking = BlockingGrid(48, 36, BooleanArray(48 * 36) { it % 48 in 23..24 && it / 48 !in 15..20 }),
                        resourcePoolsOverride = BooleanArray(48 * 36) { it % 48 in setOf(6, 41) && it / 48 in setOf(10, 25) },
                    )
                    base.copy(scenarioId = id, map = map)
                }
            }
            val pairs = listOf(
                listOf(agent("standard"), agent("reference", squads = false)),
                listOf(agent("rush", AiPersonality.AGGRESSIVE), agent("guard", AiPersonality.DEFENSIVE)),
            )
            return pairs.flatMap { pair ->
                val config = TournamentConfig(pair.first().agentId, "series", seeds, steps, gitSha = sha, tieBreakBySurvivingValue = false)
                TournamentRunner.runPairedMaps(pair, maps, config).onEach {
                    it.writeAll(root.resolve(pair.first().agentId + "-" + it.manifest.scenarioId))
                }
            }
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val output = Path.of(args.first())
            require(!Files.exists(output))
            export(output, args.drop(1).map(String::toInt).ifEmpty { listOf(11, 17) }, 14400, ExperimentManifest.resolveGitSha())
        }
    }
}
