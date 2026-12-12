package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.BlueprintRecruitmentScope
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Locale

/**
 * Zero-native-compilation stdin/stdout JSONL persistent worker daemon driving [ResearchEnvironment]
 * (`ADR-024 §2.4` / `ENG-P027-009`).
 *
 * Protocol invariants:
 * - One UTF-8 JSON object per `\n`-terminated line on stdin; one UTF-8 JSON object per `\n`-terminated
 *   line flushed immediately on stdout.
 * - `main()` redirects `System.out` to `System.err` before serving so incidental logs never corrupt
 *   the JSONL protocol stream.
 * - Cleanly closes [ResearchEnvironment] and exits immediately with status 0 on `"close"` / `"shutdown"`,
 *   stdin EOF, or broken output pipe, leaving zero zombie processes behind.
 */
class ResearchWorkerDaemon(
    private val env: ResearchEnvironment = ResearchEnvironment(),
    private val samples: SampleSession? = null,
) : AutoCloseable {
    private var lastIncludeFlat: Boolean = false

    fun serve(input: InputStream, output: OutputStream) {
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(output, StandardCharsets.UTF_8))
        try {
            while (true) {
                val rawLine = reader.readLine() ?: break
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val (responseJson, shouldStop) = handleLine(line)
                writer.write(responseJson)
                writer.write('\n'.code)
                writer.flush()
                if (shouldStop) break
            }
        } catch (_: IOException) {
            // Broken pipe / closed client stream: exit cleanly without stack-trace noise.
        } finally {
            close()
        }
    }

    internal fun handleLine(line: String): Pair<String, Boolean> {
        val req = try {
            val parsed = JsonValue.readJSON(line)
            if (!parsed.isObject) {
                return errorJson("invalid-request", "Request must be a JSON object") to false
            }
            parsed.asObject()
        } catch (e: Exception) {
            return errorJson("invalid-json", e.message ?: "Failed to parse JSON") to false
        }

        val op = req.getString("op", "").trim().lowercase(Locale.US)
        return try {
            when (op) {
                "sample" -> checkNotNull(samples) { "Host samples disabled" }.handle(req) to false
                "ping" -> pingJson() to false
                "list_scenarios" -> listScenariosJson() to false
                "reset" -> handleReset(req) to false
                "step" -> handleStep(req) to false
                "batch_eval" -> handleBatchEval(req) to false
                "close", "shutdown" -> {
                    env.close()
                    "{\"ok\":true,\"closed\":true}" to true
                }
                else -> errorJson("unknown-op", "Unsupported op '$op'") to false
            }
        } catch (e: Exception) {
            errorJson("execution-error", e.message ?: e.javaClass.simpleName) to false
        }
    }

    override fun close() {
        env.close()
    }

    private fun handleReset(req: JsonObject): String {
        val scenarioId = req.getString("scenarioId", RwreBenchV1.MACRO_LAND_DUEL)
        val seed = req.getInt("seed", 101)
        val agentPlayerId = req.getString("agentPlayerId", "p1")
        val opponentVal = req.get("opponent")
        val opponent = if (opponentVal != null && !opponentVal.isNull) {
            require(opponentVal.isString) { "'opponent' must be a string" }
            RwreBaselineBot.parse(opponentVal.asString())
        } else {
            null
        }
        val maxStepsVal = req.get("maxSteps")
        val maxSteps = if (maxStepsVal != null && !maxStepsVal.isNull) {
            require(maxStepsVal.isNumber) { "'maxSteps' must be an integer" }
            maxStepsVal.asInt()
        } else {
            null
        }
        val includeFlat = req.getBoolean("includeFlat", false)
        val configVal = req.get("config")
        val config = if (configVal != null && !configVal.isNull) {
            require(configVal.isObject) { "'config' must be a JSON object" }
            parseKinematicsConfig(configVal.asObject())
        } else {
            KinematicsExperimentConfig.DEFAULT
        }
        lastIncludeFlat = includeFlat

        val res = env.reset(
            seed = seed,
            scenarioId = scenarioId,
            config = config,
            agentPlayerId = agentPlayerId,
            opponentBot = opponent,
            maxStepsOverride = maxSteps,
        )
        return stepResultJson(res, includeFlat)
    }

    private fun handleStep(req: JsonObject): String {
        val frameSkip = req.getInt("frameSkip", 1)
        require(frameSkip >= 1) { "frameSkip must be >= 1" }
        val includeFlat = req.get("includeFlat")?.takeIf { it.isBoolean }?.asBoolean() ?: lastIncludeFlat
        val actionsVal = req.get("actions")
        val actions = if (actionsVal != null && !actionsVal.isNull) {
            require(actionsVal.isArray) { "'actions' must be a JSON array" }
            parseActions(actionsVal.asArray())
        } else {
            emptyList()
        }
        val res = env.step(frameSkip = frameSkip, actions = actions)
        return stepResultJson(res, includeFlat)
    }

    private fun handleBatchEval(req: JsonObject): String {
        val scenarioId = req.getString("scenarioId", RwreBenchV1.MACRO_LAND_DUEL)
        val steps = req.getInt("steps", 120)
        require(steps >= 1) { "batch_eval steps must be >= 1" }
        val frameSkip = req.getInt("frameSkip", 10)
        require(frameSkip >= 1) { "batch_eval frameSkip must be >= 1" }
        val opponentVal = req.get("opponent")
        val opponent = if (opponentVal != null && !opponentVal.isNull) {
            require(opponentVal.isString) { "'opponent' must be a string" }
            RwreBaselineBot.parse(opponentVal.asString())
        } else {
            null
        }
        val seedsVal = req.get("seeds")
        val seeds = if (seedsVal != null && !seedsVal.isNull) {
            require(seedsVal.isArray && seedsVal.asArray().size() > 0) { "'seeds' must be a non-empty integer array" }
            val arr = seedsVal.asArray()
            (0 until arr.size()).map { arr.get(it).asInt() }
        } else {
            listOf(101)
        }
        val configVal = req.get("config")
        val config = if (configVal != null && !configVal.isNull) {
            require(configVal.isObject) { "'config' must be a JSON object" }
            parseKinematicsConfig(configVal.asObject())
        } else {
            KinematicsExperimentConfig.DEFAULT
        }

        val sb = StringBuilder()
        sb.append("{\"ok\":true,\"scenarioId\":\"").append(ResearchStateHash.escapeJson(scenarioId)).append("\",\"runs\":[")
        val batchEnv = ResearchEnvironment()
        try {
            seeds.forEachIndexed { idx, seed ->
                if (idx > 0) sb.append(',')
                var last = batchEnv.reset(
                    seed = seed,
                    scenarioId = scenarioId,
                    config = config,
                    opponentBot = opponent,
                    maxStepsOverride = steps,
                )
                var remaining = steps
                while (!last.done && remaining > 0) {
                    val advance = minOf(frameSkip, remaining)
                    last = batchEnv.step(frameSkip = advance, actions = emptyList())
                    remaining -= advance
                }
                val om = last.omniscientMetrics
                val stepsPlayed = if (batchEnv.hasAdvancedSteps) om.stepIndex + 1L else 0L
                sb.append('{')
                sb.append("\"seed\":").append(seed).append(',')
                sb.append("\"stepsPlayed\":").append(stepsPlayed).append(',')
                sb.append("\"done\":").append(last.done).append(',')
                sb.append("\"matchOutcomeKind\":\"").append(om.matchOutcomeKind).append("\",")
                sb.append("\"ownAliveUnits\":").append(om.ownAliveUnits).append(',')
                sb.append("\"enemyAliveUnits\":").append(om.enemyAliveUnits).append(',')
                sb.append("\"ownTotalHp\":").append(fmtD(om.ownTotalHp)).append(',')
                sb.append("\"enemyTotalHp\":").append(fmtD(om.enemyTotalHp)).append(',')
                sb.append("\"finalStateSha256\":\"").append(om.stateSha256).append('"')
                sb.append('}')
            }
        } finally {
            batchEnv.close()
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun parseKinematicsConfig(obj: JsonObject): KinematicsExperimentConfig {
        val envModeRaw = obj.getString("envelopeMode", EnvelopeMode.THREE_TIER_PROGRESSIVE.name)
        val envMode = EnvelopeMode.entries.firstOrNull { it.name.equals(envModeRaw, ignoreCase = true) }
            ?: throw IllegalArgumentException("Unknown envelopeMode '$envModeRaw'")
        return KinematicsExperimentConfig(
            enableOrca = obj.getBoolean("enableOrca", true),
            orcaMaxNeighbors = obj.getInt("orcaMaxNeighbors", 24),
            adaptiveOpenWaterNeighbors = obj.getBoolean("adaptiveOpenWaterNeighbors", true),
            enableSoftSeparation = obj.getBoolean("enableSoftSeparation", true),
            envelopeMode = envMode,
            enableFlowGateCongestion = obj.getBoolean("enableFlowGateCongestion", true),
            avoidanceThreads = obj.getInt("avoidanceThreads", 1),
        )
    }

    private fun parseActions(arr: JsonArray): List<ResearchAction> {
        if (arr.size() == 0) return emptyList()
        val out = ArrayList<ResearchAction>(arr.size())
        for (i in 0 until arr.size()) {
            val raw = arr.get(i)
            require(raw.isObject) { "Action at index $i must be a JSON object" }
            val item = raw.asObject()
            val kind = item.getString("type", "").trim().lowercase(Locale.US)
            out.add(parseSingleAction(kind, item))
        }
        return out
    }

    private fun parseSingleAction(kind: String, obj: JsonObject): ResearchAction = when (kind) {
        "move" -> ResearchAction.Move(
            unitId = obj.getString("unitId", ""),
            targetX = obj.getDouble("targetX", 0.0),
            targetY = obj.getDouble("targetY", 0.0),
            append = obj.getBoolean("append", false),
        )
        "attack_move" -> ResearchAction.AttackMove(
            unitId = obj.getString("unitId", ""),
            targetX = obj.getDouble("targetX", 0.0),
            targetY = obj.getDouble("targetY", 0.0),
            append = obj.getBoolean("append", false),
        )
        "attack" -> ResearchAction.Attack(
            unitId = obj.getString("unitId", ""),
            targetUnitId = obj.getString("targetUnitId", ""),
            append = obj.getBoolean("append", false),
        )
        "produce" -> ResearchAction.Produce(
            factoryUnitId = obj.getString("factoryUnitId", ""),
            unitTypeId = obj.getString("unitTypeId", ""),
        )
        "build" -> ResearchAction.Build(
            builderUnitId = obj.getString("builderUnitId", ""),
            buildingTypeId = obj.getString("buildingTypeId", ""),
            targetX = obj.getDouble("targetX", 0.0),
            targetY = obj.getDouble("targetY", 0.0),
            append = obj.getBoolean("append", false),
        )
        "stop" -> ResearchAction.Stop(unitId = obj.getString("unitId", ""))
        "hold_position" -> ResearchAction.HoldPosition(unitId = obj.getString("unitId", ""))
        "group_move" -> ResearchAction.GroupMove(
            unitIds = readStringList(obj.get("unitIds")),
            targetX = obj.getDouble("targetX", 0.0),
            targetY = obj.getDouble("targetY", 0.0),
            cohortEscort = obj.getBoolean("cohortEscort", false),
            append = obj.getBoolean("append", false),
        )
        "group_attack_move" -> ResearchAction.GroupAttackMove(
            unitIds = readStringList(obj.get("unitIds")),
            targetX = obj.getDouble("targetX", 0.0),
            targetY = obj.getDouble("targetY", 0.0),
            cohortEscort = obj.getBoolean("cohortEscort", false),
            append = obj.getBoolean("append", false),
        )
        "place_blueprint" -> {
            val scopeRaw = obj.getString("recruitmentScope", BlueprintRecruitmentScope.GLOBAL_PLAN.name)
            val scope = BlueprintRecruitmentScope.entries.firstOrNull { it.name.equals(scopeRaw, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unknown recruitmentScope '$scopeRaw'")
            ResearchAction.PlaceBlueprint(
                desiredTypeId = obj.getString("desiredTypeId", ""),
                targetX = obj.getDouble("targetX", 0.0),
                targetY = obj.getDouble("targetY", 0.0),
                recruitmentScope = scope,
            )
        }
        "cancel_blueprint" -> ResearchAction.CancelBlueprint(
            blueprintIds = readStringList(obj.get("blueprintIds")),
        )
        else -> throw IllegalArgumentException("Unsupported action type '$kind'")
    }

    private fun readStringList(value: JsonValue?): List<String> {
        if (value == null || value.isNull) return emptyList()
        require(value.isArray) { "Expected a JSON array of strings" }
        val arr = value.asArray()
        return (0 until arr.size()).map { arr.get(it).asString() }
    }

    private fun pingJson(): String =
        "{\"ok\":true,\"protocolVersion\":$PROTOCOL_VERSION,\"engineVersion\":\"${ResearchStateHash.RESEARCH_ENGINE_VERSION}\"}"

    private fun listScenariosJson(): String = buildString {
        append("{\"ok\":true,\"suite\":\"RWRE-Bench v1\",\"scenarios\":[")
        RwreBenchV1.scenarios.forEachIndexed { idx, s ->
            if (idx > 0) append(',')
            append('{')
            append("\"scenarioId\":\"").append(ResearchStateHash.escapeJson(s.scenarioId)).append("\",")
            append("\"tier\":\"").append(s.tier.name).append("\",")
            append("\"title\":\"").append(ResearchStateHash.escapeJson(s.title)).append("\",")
            append("\"mapWidthTiles\":").append(s.mapWidthTiles).append(',')
            append("\"mapHeightTiles\":").append(s.mapHeightTiles).append(',')
            append("\"defaultMaxSteps\":").append(s.defaultMaxSteps).append(',')
            append("\"supportsFogOfWar\":").append(s.supportsFogOfWar).append(',')
            append("\"defaultOpponent\":\"").append(s.defaultOpponent.name).append('"')
            append('}')
        }
        append("],\"baselines\":[")
        RwreBaselineBot.entries.forEachIndexed { idx, b ->
            if (idx > 0) append(',')
            append('"').append(b.name).append('"')
        }
        append("]}")
    }

    private fun stepResultJson(res: ResearchStepResult, includeFlat: Boolean): String = buildString {
        val auth = res.authorizedObservation
        val om = res.omniscientMetrics
        val ill = res.illegalActions
        append("{\"ok\":true,")
        append("\"scenarioId\":\"").append(ResearchStateHash.escapeJson(res.scenarioId)).append("\",")
        append("\"seed\":").append(res.seed).append(',')
        append("\"done\":").append(res.done).append(',')
        append("\"authorizedObservation\":{")
        append("\"playerId\":\"").append(ResearchStateHash.escapeJson(auth.playerId)).append("\",")
        append("\"stepIndex\":").append(auth.stepIndex).append(',')
        append("\"simulationTime\":").append(fmtD(auth.simulationTime)).append(',')
        append("\"credits\":").append(fmtD(auth.credits)).append(',')
        append("\"visibleUnitCount\":").append(auth.playerObservation.units.size).append(',')
        append("\"units\":[")
        auth.playerObservation.units.sortedBy { it.unitId }.forEachIndexed { idx, u ->
            if (idx > 0) append(',')
            append('{')
            append("\"unitId\":\"").append(ResearchStateHash.escapeJson(u.unitId)).append("\",")
            append("\"ownerPlayerId\":\"").append(ResearchStateHash.escapeJson(u.ownerPlayerId)).append("\",")
            append("\"typeId\":\"").append(ResearchStateHash.escapeJson(u.typeId)).append("\",")
            append("\"x\":").append(fmtD(u.position.x)).append(',')
            append("\"y\":").append(fmtD(u.position.y)).append(',')
            append("\"heading\":").append(fmtD(u.heading)).append(',')
            val hp = u.health
            append("\"health\":").append(if (hp != null) fmtD(hp) else "null").append(',')
            append("\"alive\":").append(u.alive)
            append('}')
        }
        append("],\"blueprints\":[")
        auth.playerObservation.constructionBlueprints.forEachIndexed { idx, bp ->
            if (idx > 0) append(',')
            append('{')
            append("\"blueprintId\":\"").append(ResearchStateHash.escapeJson(bp.blueprintId)).append("\",")
            append("\"desiredTypeId\":\"").append(ResearchStateHash.escapeJson(bp.desiredTypeId)).append("\",")
            append("\"x\":").append(fmtD(bp.position.x)).append(',')
            append("\"y\":").append(fmtD(bp.position.y))
            append('}')
        }
        append(']')
        if (includeFlat) {
            append(",\"flat\":").append(auth.flatBuffer.toJsonObject())
        }
        append("},\"omniscientMetrics\":{")
        append("\"stepIndex\":").append(om.stepIndex).append(',')
        append("\"simulationTime\":").append(fmtD(om.simulationTime)).append(',')
        append("\"done\":").append(om.done).append(',')
        append("\"matchOutcomeKind\":\"").append(om.matchOutcomeKind).append("\",")
        append("\"winnerPlayerId\":").append(
            if (om.winnerPlayerId != null) "\"${ResearchStateHash.escapeJson(om.winnerPlayerId)}\"" else "null",
        ).append(',')
        append("\"ownAliveUnits\":").append(om.ownAliveUnits).append(',')
        append("\"enemyAliveUnits\":").append(om.enemyAliveUnits).append(',')
        append("\"ownTotalHp\":").append(fmtD(om.ownTotalHp)).append(',')
        append("\"enemyTotalHp\":").append(fmtD(om.enemyTotalHp)).append(',')
        append("\"ownCredits\":").append(fmtD(om.ownCredits)).append(',')
        append("\"enemyCredits\":").append(fmtD(om.enemyCredits)).append(',')
        append("\"stateSha256\":\"").append(om.stateSha256).append('"')
        append("},\"illegalActions\":{")
        append("\"stepAcceptedCount\":").append(ill.stepAcceptedCount).append(',')
        append("\"stepRejectedCount\":").append(ill.stepRejectedCount).append(',')
        append("\"totalRejectedCount\":").append(ill.totalRejectedCount).append(',')
        append("\"stepRejectionReasons\":").append(intMapJson(ill.stepRejectionReasons)).append(',')
        append("\"totalRejectionReasons\":").append(intMapJson(ill.totalRejectionReasons))
        append("}}")
    }

    private fun intMapJson(map: Map<String, Int>): String = buildString {
        append('{')
        map.entries.sortedBy { it.key }.forEachIndexed { idx, (k, v) ->
            if (idx > 0) append(',')
            append('"').append(ResearchStateHash.escapeJson(k)).append("\":").append(v)
        }
        append('}')
    }

    private fun errorJson(code: String, message: String): String =
        "{\"ok\":false,\"errorCode\":\"${ResearchStateHash.escapeJson(code)}\"," +
            "\"errorMessage\":\"${ResearchStateHash.escapeJson(message)}\"}"

    companion object {
        const val PROTOCOL_VERSION: Int = 1

        private fun fmtD(v: Double): String =
            String.format(Locale.US, "%.6f", if (v.isFinite()) v else 0.0)

        @JvmStatic
        fun main(args: Array<String>) {
            val protocolOut = System.out
            System.setOut(System.err)
            val samples = if (args.firstOrNull() == "--samples") {
                require(args.size <= 2)
                SampleSession(args.getOrNull(1)?.let { Path.of(it) })
            } else null
            ResearchWorkerDaemon(samples = samples).use { daemon ->
                daemon.serve(System.`in`, protocolOut)
            }
        }
    }
}
