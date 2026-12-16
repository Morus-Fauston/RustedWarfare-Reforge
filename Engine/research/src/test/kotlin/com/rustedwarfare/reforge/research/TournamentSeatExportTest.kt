package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory
import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TournamentSeatExportTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun exportsBothAssignmentsForEachSeed() {
        export(root)
        for (pair in listOf("easy", "hard")) {
            val directory = root.resolve(pair)
            assertEquals(5, Files.readAllLines(directory.resolve("matches.csv")).size)
            assertTrue(Files.isRegularFile(directory.resolve("ExperimentManifest.json")))
        }
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) = export(Path.of(args.first()), args.drop(1).map(String::toInt).ifEmpty { listOf(101, 202) })

        private fun export(root: Path, seeds: List<Int> = listOf(101, 202)) {
            require(Files.list(root).use { it.findAny().isEmpty })
            val scenario = EngP027008TrackBTournamentAndSearchTest()::buildSymmetricSkirmishScenario
            for (level in listOf(BasicAiDifficulty.EASY, BasicAiDifficulty.HARD)) {
                val label = level.name.lowercase()
                val agents = listOf(level, BasicAiDifficulty.NORMAL).map { difficulty ->
                    TournamentAgent(difficulty.name.lowercase()) { BasicAiControllerFactory.create(difficulty) }
                }
                val config = TournamentConfig(
                    experimentId = "side-swap-$label",
                    scenarioId = "trackb-symmetric-skirmish",
                    seeds = seeds,
                    maxStepsPerMatch = 360,
                )
                val report = TournamentRunner.runRoundRobin(agents, scenario, config)
                assertEquals(config.seeds, report.matches.chunked(2).map { it.first().seed })
                for ((forward, reverse) in report.matches.chunked(2)) {
                    assertEquals(forward.seed, reverse.seed)
                    assertEquals(forward.scenarioSha256, reverse.scenarioSha256)
                    assertEquals(forward.seatOneAgentId, reverse.seatTwoAgentId)
                    assertEquals(forward.seatTwoAgentId, reverse.seatOneAgentId)
                }
                report.writeAll(root.resolve(label))
            }
        }
    }
}
