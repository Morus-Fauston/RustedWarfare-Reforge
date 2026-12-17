package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.Observation
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.pow
import kotlin.math.sqrt

/** Registered AI competitor participating in a [TournamentRunner] round-robin evaluation. */
data class TournamentAgent(
    val agentId: String,
    val controllerFactory: () -> AiController,
) {
    init {
        require(agentId.isNotBlank()) { "agentId must not be blank" }
    }
}

/** Configuration for a multi-seed side-swapping Round-Robin tournament (`ADR-024 §2.4` / `ENG-P027-008`). */
data class TournamentConfig(
    val experimentId: String,
    val scenarioId: String,
    val seeds: List<Int>,
    val maxStepsPerMatch: Int,
    val stepDelta: Double = 1.0,
    val deltaUnit: String = "sim-tick",
    val initialElo: Double = 1200.0,
    val eloKFactor: Double = 32.0,
    val kinematicsConfig: KinematicsExperimentConfig = KinematicsExperimentConfig.DEFAULT,
    val tieBreakBySurvivingValue: Boolean = true,
    val gitSha: String = ExperimentManifest.resolveGitSha(),
    val measureSeats: Boolean = false,
) {
    init {
        require(experimentId.isNotBlank()) { "experimentId must not be blank" }
        require(scenarioId.isNotBlank()) { "scenarioId must not be blank" }
        require(seeds.isNotEmpty()) { "seeds must not be empty" }
        require(maxStepsPerMatch >= 1) { "maxStepsPerMatch must be >= 1" }
        require(stepDelta > 0.0 && stepDelta.isFinite()) { "stepDelta must be positive and finite" }
        require(deltaUnit.isNotBlank()) { "deltaUnit must not be blank" }
        require(initialElo.isFinite()) { "initialElo must be finite" }
        require(eloKFactor > 0.0 && eloKFactor.isFinite()) { "eloKFactor must be positive and finite" }
    }
}

/** Single completed match record inside a [TournamentReport]. */
data class TournamentMatchRecord(
    val matchIndex: Int,
    val seed: Int,
    val seatOnePlayerId: String,
    val seatTwoPlayerId: String,
    val seatOneAgentId: String,
    val seatTwoAgentId: String,
    val winnerAgentId: String?,
    val terminationReason: String,
    val stepsPlayed: Int,
    val seatOneSurvivingValue: Double,
    val seatTwoSurvivingValue: Double,
    val finalStateSha256: String,
    val scenarioSha256: String,
    val seatStats: List<TournamentSeatStats> = emptyList(),
)

/** Aggregated standings, Wilson 95% confidence interval, and Elo rating for one [TournamentAgent]. */
data class AgentTournamentStanding(
    val agentId: String,
    val games: Int,
    val wins: Int,
    val draws: Int,
    val losses: Int,
    val winRate: Double,
    val drawRate: Double,
    val scoreRate: Double,
    val scoreCi95Low: Double,
    val scoreCi95High: Double,
    val elo: Double,
)

/** Complete reproducible report of a multi-seed side-swapping Round-Robin tournament. */
data class TournamentReport(
    val manifest: ExperimentManifest,
    val standings: List<AgentTournamentStanding>,
    val matches: List<TournamentMatchRecord>,
) {
    fun toStandingsCsv(): String = buildString {
        appendLine("agent_id,games,wins,draws,losses,win_rate,draw_rate,score_rate,ci95_low,ci95_high,elo")
        for (s in standings) {
            append(csvEscape(s.agentId)).append(',')
            append(s.games).append(',')
            append(s.wins).append(',')
            append(s.draws).append(',')
            append(s.losses).append(',')
            append(fmt(s.winRate, 4)).append(',')
            append(fmt(s.drawRate, 4)).append(',')
            append(fmt(s.scoreRate, 4)).append(',')
            append(fmt(s.scoreCi95Low, 4)).append(',')
            append(fmt(s.scoreCi95High, 4)).append(',')
            appendLine(fmt(s.elo, 2))
        }
    }

    fun toMatchesCsv(): String = buildString {
        val measured = matches.any { it.seatStats.isNotEmpty() }
        append(
            "match_index,seed,seat1_player,seat2_player,seat1_agent,seat2_agent,winner_agent," +
                "termination,steps_played,seat1_value,seat2_value,final_sha256,scenario_sha256",
        )
        if (measured) append(",seat1_stats,seat2_stats")
        appendLine()
        for (m in matches) {
            require(m.seatStats.size == if (measured) 2 else 0)
            append(m.matchIndex).append(',')
            append(m.seed).append(',')
            append(csvEscape(m.seatOnePlayerId)).append(',')
            append(csvEscape(m.seatTwoPlayerId)).append(',')
            append(csvEscape(m.seatOneAgentId)).append(',')
            append(csvEscape(m.seatTwoAgentId)).append(',')
            append(csvEscape(m.winnerAgentId ?: "DRAW")).append(',')
            append(csvEscape(m.terminationReason)).append(',')
            append(m.stepsPlayed).append(',')
            append(fmt(m.seatOneSurvivingValue, 2)).append(',')
            append(fmt(m.seatTwoSurvivingValue, 2)).append(',')
            append(csvEscape(m.finalStateSha256)).append(',')
            append(m.scenarioSha256)
            for (stats in m.seatStats) append(',').append(csvEscape(stats.json()))
            appendLine()
        }
    }

    fun toMarkdown(): String = buildString {
        appendLine("# Round-Robin Tournament Report: ${manifest.experimentId}")
        appendLine()
        appendLine("- Scenario: `${manifest.scenarioId}` (`sha256=${manifest.scenarioSha256.take(12)}`)")
        appendLine("- Engine: `${manifest.engineVersion}` (`git=${manifest.gitSha.take(12)}`)")
        appendLine("- Seeds: `${manifest.seeds.joinToString(", ")}` (${matches.size} total games, symmetric side-swap)")
        appendLine()
        appendLine("## Standings")
        appendLine()
        appendLine("| Rank | Agent | Games | W / D / L | Win Rate | Draw Rate | Score (Wilson 95% CI) | Elo |")
        appendLine("|---:|---|---:|---:|---:|---:|---:|---:|")
        standings.forEachIndexed { idx, s ->
            appendLine(
                "| ${idx + 1} | `${s.agentId}` | ${s.games} | ${s.wins} / ${s.draws} / ${s.losses} | " +
                    "${fmt(s.winRate * 100.0, 1)}% | ${fmt(s.drawRate * 100.0, 1)}% | " +
                    "${fmt(s.scoreRate * 100.0, 1)}% [${fmt(s.scoreCi95Low * 100.0, 1)}%, ${fmt(s.scoreCi95High * 100.0, 1)}%] | " +
                    "${fmt(s.elo, 1)} |",
            )
        }
    }

    fun toJson(): String = buildString {
        append("{\n")
        append("  \"experimentId\": \"").append(ResearchStateHash.escapeJson(manifest.experimentId)).append("\",\n")
        append("  \"scenarioId\": \"").append(ResearchStateHash.escapeJson(manifest.scenarioId)).append("\",\n")
        append("  \"engineVersion\": \"").append(ResearchStateHash.escapeJson(manifest.engineVersion)).append("\",\n")
        append("  \"matchCount\": ").append(matches.size).append(",\n")
        append("  \"standings\": [\n")
        standings.forEachIndexed { idx, s ->
            append("    {")
            append("\"agentId\": \"").append(ResearchStateHash.escapeJson(s.agentId)).append("\", ")
            append("\"games\": ").append(s.games).append(", ")
            append("\"wins\": ").append(s.wins).append(", ")
            append("\"draws\": ").append(s.draws).append(", ")
            append("\"losses\": ").append(s.losses).append(", ")
            append("\"winRate\": ").append(fmt(s.winRate, 6)).append(", ")
            append("\"drawRate\": ").append(fmt(s.drawRate, 6)).append(", ")
            append("\"scoreRate\": ").append(fmt(s.scoreRate, 6)).append(", ")
            append("\"scoreCi95Low\": ").append(fmt(s.scoreCi95Low, 6)).append(", ")
            append("\"scoreCi95High\": ").append(fmt(s.scoreCi95High, 6)).append(", ")
            append("\"elo\": ").append(fmt(s.elo, 4))
            append(if (idx + 1 < standings.size) "},\n" else "}\n")
        }
        append("  ]\n")
        append("}\n")
    }

    fun writeAll(outputDir: Path) {
        Files.createDirectories(outputDir)
        manifest.writeJson(outputDir.resolve("ExperimentManifest.json"))
        Files.writeString(outputDir.resolve("standings.csv"), toStandingsCsv(), StandardCharsets.UTF_8)
        Files.writeString(outputDir.resolve("matches.csv"), toMatchesCsv(), StandardCharsets.UTF_8)
        Files.writeString(outputDir.resolve("tournament_summary.md"), toMarkdown(), StandardCharsets.UTF_8)
        Files.writeString(outputDir.resolve("tournament_summary.json"), toJson(), StandardCharsets.UTF_8)
    }

    private companion object {
        fun fmt(v: Double, decimals: Int): String = String.format(Locale.US, "%.${decimals}f", v)

        fun csvEscape(value: String): String {
            if (value.none { it == ',' || it == '"' || it == '\n' || it == '\r' }) return value
            return buildString(value.length + 2) {
                append('"')
                for (ch in value) {
                    if (ch == '"') append("\"\"") else append(ch)
                }
                append('"')
            }
        }
    }
}

/**
 * Deterministic multi-seed side-swapping Round-Robin & Elo tournament runner over pluggable
 * [AiController] agents (`ADR-024 §2.4` / `ENG-P027-008`).
 *
 * For every ordered pair `(A, B)` with `i < j` and every `seed` in [TournamentConfig.seeds],
 * executes both `(seat1 = A, seat2 = B)` and `(seat1 = B, seat2 = A)` to eliminate spawn-side bias,
 * computes zero-sum standard Elo ratings in deterministic match order, and reports Wilson 95%
 * confidence intervals alongside a full [ExperimentManifest].
 */
object TournamentRunner {
    private const val Z_95: Double = 1.959963984540054

    /** Use actual outcomes on each named map. Unfinished games are draws regardless of
     * surviving value, and callback timing has no influence on the result. */
    fun runPairedMaps(
        agents: List<TournamentAgent>,
        maps: Map<String, (Int) -> Scenario>,
        config: TournamentConfig,
    ): List<TournamentReport> {
        require(agents.size == 2 && maps.isNotEmpty())
        return maps.map { (id, factory) ->
            runRoundRobin(agents, factory, config.copy(scenarioId = id, measureSeats = true))
        }
    }

    fun runRoundRobin(
        agents: List<TournamentAgent>,
        scenarioFactory: (seed: Int) -> Scenario,
        config: TournamentConfig,
    ): TournamentReport {
        require(agents.size >= 2) { "Round-Robin tournament requires at least 2 agents" }
        require(agents.map { it.agentId }.distinct().size == agents.size) {
            "Tournament agentIds must be unique"
        }

        if (config.measureSeats) {
            require(config.gitSha.matches(Regex("[a-fA-F0-9]{40}")))
            require(config.seeds.distinct().size == config.seeds.size)
            require(agents.all { ',' !in it.agentId && it.agentId != "DRAW" })
        }
        val probeScenario = scenarioFactory(config.seeds.first())
        val contentSha = ResearchStateHash.contentSha256(probeScenario.unitDefinitions)
        val scenarioSha = ResearchStateHash.scenarioSha256(probeScenario)

        val eloByAgent = LinkedHashMap<String, Double>(agents.size * 2)
        val statsByAgent = LinkedHashMap<String, MutableStanding>(agents.size * 2)
        for (agent in agents) {
            eloByAgent[agent.agentId] = config.initialElo
            statsByAgent[agent.agentId] = MutableStanding()
        }

        val matches = ArrayList<TournamentMatchRecord>()
        var matchIndex = 0
        for (seed in config.seeds) {
            for (i in 0 until agents.size) {
                for (j in i + 1 until agents.size) {
                    val agentA = agents[i]
                    val agentB = agents[j]
                    val pairings = listOf(agentA to agentB, agentB to agentA)
                    for ((seatOneAgent, seatTwoAgent) in pairings) {
                        val scenario = scenarioFactory(seed)
                        if (config.measureSeats) {
                            require(ResearchStateHash.contentSha256(scenario.unitDefinitions) == contentSha)
                        }
                        val record = playSingleMatch(
                            matchIndex = matchIndex++,
                            seed = seed,
                            scenario = scenario,
                            seatOneAgent = seatOneAgent,
                            seatTwoAgent = seatTwoAgent,
                            config = config,
                        )
                        matches.add(record)
                        applyMatchResult(
                            record = record,
                            statsByAgent = statsByAgent,
                            eloByAgent = eloByAgent,
                            kFactor = config.eloKFactor,
                        )
                    }
                }
            }
        }

        if (config.measureSeats) {
            val setups = mutableMapOf<String, SeatSetup>()
            val hashes = mutableMapOf(config.seeds.first() to scenarioSha)
            for (m in matches) {
                require(hashes.getOrPut(m.seed) { m.scenarioSha256 } == m.scenarioSha256)
                for ((i, id) in listOf(m.seatOneAgentId, m.seatTwoAgentId).withIndex()) {
                    val setup = m.seatStats[i].setup
                    require(setups.getOrPut(id) { setup } == setup) { "Controller changed for $id" }
                }
            }
        }
        val standings = agents.map { agent ->
            val st = statsByAgent.getValue(agent.agentId)
            val games = st.games
            val winRate = if (games > 0) st.wins.toDouble() / games else 0.0
            val drawRate = if (games > 0) st.draws.toDouble() / games else 0.0
            val scorePoints = st.wins.toDouble() + 0.5 * st.draws.toDouble()
            val scoreRate = if (games > 0) scorePoints / games else 0.0
            val (ciLow, ciHigh) = wilsonCi95(scorePoints, games)
            AgentTournamentStanding(
                agentId = agent.agentId,
                games = games,
                wins = st.wins,
                draws = st.draws,
                losses = st.losses,
                winRate = winRate,
                drawRate = drawRate,
                scoreRate = scoreRate,
                scoreCi95Low = ciLow,
                scoreCi95High = ciHigh,
                elo = eloByAgent.getValue(agent.agentId),
            )
        }.sortedWith(
            compareByDescending<AgentTournamentStanding> { it.elo }
                .thenByDescending { it.scoreRate }
                .thenBy { it.agentId },
        )

        val manifest = ExperimentManifest(
            experimentId = config.experimentId,
            gitSha = config.gitSha,
            contentSha256 = contentSha,
            scenarioId = config.scenarioId,
            scenarioSha256 = scenarioSha,
            config = config.kinematicsConfig,
            policyName = "RoundRobin(${agents.joinToString(",") { it.agentId }})",
            flowModulatorName = "NONE",
            seeds = config.seeds,
            stepsPerSeed = config.maxStepsPerMatch,
        )
        return TournamentReport(
            manifest = manifest,
            standings = standings,
            matches = matches,
        )
    }

    private class MutableStanding(
        var games: Int = 0,
        var wins: Int = 0,
        var draws: Int = 0,
        var losses: Int = 0,
    )

    private fun playSingleMatch(
        matchIndex: Int,
        seed: Int,
        scenario: Scenario,
        seatOneAgent: TournamentAgent,
        seatTwoAgent: TournamentAgent,
        config: TournamentConfig,
    ): TournamentMatchRecord {
        val aiSeats = scenario.players.filter { it.control == PlayerControl.AI }
        require(aiSeats.size >= 2) {
            "Tournament scenario '${scenario.scenarioId}' must declare at least 2 PlayerControl.AI seats"
        }
        val seatOneId = aiSeats[0].playerId
        val seatTwoId = aiSeats[1].playerId

        val scenarioHash = ResearchStateHash.scenarioSha256(scenario)
        val init = SimulationContext.initialize(scenario, config.kinematicsConfig)
        require(init is com.rustedwarfare.reforge.core.sim.InitResult.Accepted) {
            "Failed to initialize tournament scenario '${scenario.scenarioId}': $init"
        }
        val ctx = init.context
        try {
            val seats = ArrayList<TournamentSeat>(2)
            val combatTypes = if (config.measureSeats) {
                require(scenario.scenarioId == config.scenarioId && aiSeats.size == 2)
                require(!scenario.map.isStrategicAiDisabled)
                val participants = scenario.players.filterNot {
                    it.playerId.equals("neutral", true) || it.teamId.equals("neutral", true)
                }
                require(participants == aiSeats)
                require(aiSeats[0].teamId.isNullOrBlank() || aiSeats[0].teamId != aiSeats[1].teamId)
                require(scenario.combatContract?.worldSeed == seed && scenario.matchRulesContract != null)
                scenario.unitDefinitions.filterValues {
                    val role = it.aiIntrospection()
                    role.moveSpeed > 0.0 && role.canAttackUnits
                }.keys
            } else emptySet()
            for ((id, agent) in listOf(seatOneId to seatOneAgent, seatTwoId to seatTwoAgent)) {
                val controller = agent.controllerFactory()
                val policy = if (config.measureSeats) TournamentSeat(id, controller).also { seats.add(it) } else controller
                ctx.registerAiController(ctx.world, id, policy)
            }

            var stepsPlayed = 0
            var lastObs: Observation = ctx.observe()
            for (stepNo in 0 until config.maxStepsPerMatch) {
                lastObs = ctx.advance(Step(stepNo.toLong(), config.stepDelta, config.deltaUnit))
                for (seat in seats) seat.sample(lastObs, combatTypes)
                stepsPlayed = stepNo + 1
                val outcome = lastObs.matchOutcome
                if (outcome != null && outcome.kind != MatchOutcomeKind.ONGOING) {
                    break
                }
            }

            val seatOneVal = survivingValue(lastObs, seatOneId, scenario)
            val seatTwoVal = survivingValue(lastObs, seatTwoId, scenario)
            val (winnerAgentId, reason) = resolveWinner(
                obs = lastObs,
                seatOnePlayerId = seatOneId,
                seatTwoPlayerId = seatTwoId,
                seatOneAgentId = seatOneAgent.agentId,
                seatTwoAgentId = seatTwoAgent.agentId,
                seatOneValue = seatOneVal,
                seatTwoValue = seatTwoVal,
                tieBreakByValue = !config.measureSeats && config.tieBreakBySurvivingValue,
            )
            val digest = ResearchStateHash.observationSha256(lastObs)
            return TournamentMatchRecord(
                matchIndex = matchIndex,
                seed = seed,
                seatOnePlayerId = seatOneId,
                seatTwoPlayerId = seatTwoId,
                seatOneAgentId = seatOneAgent.agentId,
                seatTwoAgentId = seatTwoAgent.agentId,
                winnerAgentId = winnerAgentId,
                terminationReason = reason,
                stepsPlayed = stepsPlayed,
                seatOneSurvivingValue = seatOneVal,
                seatTwoSurvivingValue = seatTwoVal,
                finalStateSha256 = digest,
                scenarioSha256 = scenarioHash,
                seatStats = seats.map { it.finish(lastObs) },
            )
        } finally {
            ctx.close()
        }
    }

    private fun survivingValue(obs: Observation, playerId: String, scenario: Scenario): Double {
        var total = obs.economy?.preciseBalances?.get(playerId)
            ?: obs.economy?.balances?.get(playerId)?.toDouble()
            ?: 0.0
        for (u in obs.units) {
            if (!u.alive || u.ownerPlayerId != playerId) continue
            val def = scenario.unitDefinitions[u.typeId]
            val price = def?.build?.price?.toDouble() ?: 0.0
            val curHp = u.health
            val maxHp = def?.maximumHealth
            val hpRatio = if (curHp != null && maxHp != null && maxHp > 0.0) {
                (curHp / maxHp).coerceIn(0.0, 1.0)
            } else {
                1.0
            }
            total += if (price > 0.0) price * (0.5 + 0.5 * hpRatio) else (curHp ?: 100.0)
        }
        return total
    }

    private fun resolveWinner(
        obs: Observation,
        seatOnePlayerId: String,
        seatTwoPlayerId: String,
        seatOneAgentId: String,
        seatTwoAgentId: String,
        seatOneValue: Double,
        seatTwoValue: Double,
        tieBreakByValue: Boolean,
    ): Pair<String?, String> {
        val outcome = obs.matchOutcome
        if (outcome != null && outcome.kind != MatchOutcomeKind.ONGOING) {
            if (outcome.kind == MatchOutcomeKind.DRAW) return null to "match-draw"
            val s1Won = seatOnePlayerId in outcome.winningPlayerIds
            val s2Won = seatTwoPlayerId in outcome.winningPlayerIds
            return when {
                s1Won && !s2Won -> seatOneAgentId to "match-victory"
                s2Won && !s1Won -> seatTwoAgentId to "match-victory"
                else -> null to "match-draw"
            }
        }
        if (!tieBreakByValue) return null to "step-limit-draw"
        val margin = maxOf(seatOneValue, seatTwoValue) * 0.05
        return when {
            seatOneValue > seatTwoValue + margin -> seatOneAgentId to "step-limit-value"
            seatTwoValue > seatOneValue + margin -> seatTwoAgentId to "step-limit-value"
            else -> null to "step-limit-draw"
        }
    }

    private fun applyMatchResult(
        record: TournamentMatchRecord,
        statsByAgent: MutableMap<String, MutableStanding>,
        eloByAgent: MutableMap<String, Double>,
        kFactor: Double,
    ) {
        val s1 = statsByAgent.getValue(record.seatOneAgentId)
        val s2 = statsByAgent.getValue(record.seatTwoAgentId)
        s1.games++
        s2.games++
        val score1: Double
        val score2: Double
        when (record.winnerAgentId) {
            record.seatOneAgentId -> {
                s1.wins++
                s2.losses++
                score1 = 1.0
                score2 = 0.0
            }
            record.seatTwoAgentId -> {
                s2.wins++
                s1.losses++
                score1 = 0.0
                score2 = 1.0
            }
            else -> {
                s1.draws++
                s2.draws++
                score1 = 0.5
                score2 = 0.5
            }
        }
        val r1 = eloByAgent.getValue(record.seatOneAgentId)
        val r2 = eloByAgent.getValue(record.seatTwoAgentId)
        val e1 = 1.0 / (1.0 + 10.0.pow((r2 - r1) / 400.0))
        val e2 = 1.0 - e1
        eloByAgent[record.seatOneAgentId] = r1 + kFactor * (score1 - e1)
        eloByAgent[record.seatTwoAgentId] = r2 + kFactor * (score2 - e2)
    }

    internal fun wilsonCi95(successes: Double, trials: Int): Pair<Double, Double> {
        if (trials <= 0) return 0.0 to 1.0
        val n = trials.toDouble()
        val p = (successes / n).coerceIn(0.0, 1.0)
        val z2 = Z_95 * Z_95
        val denom = 1.0 + z2 / n
        val center = (p + z2 / (2.0 * n)) / denom
        val radius = (Z_95 * sqrt((p * (1.0 - p) + z2 / (4.0 * n)) / n)) / denom
        return (center - radius).coerceIn(0.0, 1.0) to (center + radius).coerceIn(0.0, 1.0)
    }
}
