package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
import com.rustedwarfare.reforge.core.sim.HoldPositionAction
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ProduceAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.StopAction
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Deterministic sparse player command recorded inside a [MicroReplay]. */
sealed interface MicroReplayCommand {
    val stepIndex: Long
    val actionId: String
    val actorPlayerId: String

    data class Move(
        override val stepIndex: Long,
        override val actionId: String,
        override val actorPlayerId: String,
        val unitId: String,
        val targetX: Double,
        val targetY: Double,
    ) : MicroReplayCommand

    data class GroupMove(
        override val stepIndex: Long,
        override val actionId: String,
        override val actorPlayerId: String,
        val unitIds: List<String>,
        val targetX: Double,
        val targetY: Double,
        val cohortEscort: Boolean = false,
    ) : MicroReplayCommand

    data class AttackMove(
        override val stepIndex: Long,
        override val actionId: String,
        override val actorPlayerId: String,
        val unitId: String,
        val targetX: Double,
        val targetY: Double,
    ) : MicroReplayCommand

    data class Build(
        override val stepIndex: Long,
        override val actionId: String,
        override val actorPlayerId: String,
        val unitId: String,
        val buildingTypeId: String,
        val targetX: Double,
        val targetY: Double,
        val buildingNonce: String,
    ) : MicroReplayCommand

    data class Produce(
        override val stepIndex: Long,
        override val actionId: String,
        override val actorPlayerId: String,
        val unitId: String,
        val unitTypeId: String,
        val unitNonce: String,
    ) : MicroReplayCommand

    data class Stop(
        override val stepIndex: Long,
        override val actionId: String,
        override val actorPlayerId: String,
        val unitId: String,
    ) : MicroReplayCommand

    data class HoldPosition(
        override val stepIndex: Long,
        override val actionId: String,
        override val actorPlayerId: String,
        val unitId: String,
    ) : MicroReplayCommand
}

/** Compact deterministic command-stream micro-replay (`ADR-024 §2.4` / `ENG-P027-007`). */
data class MicroReplay(
    val formatVersion: Int = 1,
    val engineVersion: String = ResearchStateHash.RESEARCH_ENGINE_VERSION,
    val scenarioId: String,
    val seed: Int,
    val config: KinematicsExperimentConfig,
    val totalSteps: Int,
    val commands: List<MicroReplayCommand>,
    val expectedFinalStateSha256: String,
)

/** Result of replaying a [MicroReplay] headlessly and verifying its final world-state SHA-256. */
data class MicroReplayVerification(
    val expectedSha256: String,
    val actualSha256: String,
    val stepsExecuted: Int,
    val commandsApplied: Int,
    val exactMatch: Boolean = expectedSha256 == actualSha256,
)

/** GZIP + canonical JSON codec producing few-KB deterministic micro-replay payloads. */
object MicroReplayCodec {
    fun encode(replay: MicroReplay): ByteArray {
        val root = JsonObject()
            .add("formatVersion", replay.formatVersion)
            .add("engineVersion", replay.engineVersion)
            .add("scenarioId", replay.scenarioId)
            .add("seed", replay.seed)
            .add("totalSteps", replay.totalSteps)
            .add("expectedFinalStateSha256", replay.expectedFinalStateSha256)
            .add("config", encodeConfig(replay.config))
            .add("commands", JsonArray().apply {
                for (cmd in replay.commands) add(encodeCommand(cmd))
            })
        val jsonBytes = root.toString().toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream(jsonBytes.size / 2 + 64)
        GZIPOutputStream(out).use { gz -> gz.write(jsonBytes) }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): MicroReplay {
        val jsonText = GZIPInputStream(ByteArrayInputStream(bytes)).use { gz ->
            gz.readBytes().toString(StandardCharsets.UTF_8)
        }
        val root = JsonValue.readJSON(jsonText).asObject()
        val cmdArr = root.get("commands").asArray()
        val cmds = ArrayList<MicroReplayCommand>(cmdArr.size())
        for (item in cmdArr) cmds += decodeCommand(item.asObject())
        return MicroReplay(
            formatVersion = root.getInt("formatVersion", 1),
            engineVersion = root.getString("engineVersion", ResearchStateHash.RESEARCH_ENGINE_VERSION),
            scenarioId = root.getString("scenarioId", ""),
            seed = root.getInt("seed", 0),
            config = decodeConfig(root.get("config").asObject()),
            totalSteps = root.getInt("totalSteps", 0),
            commands = cmds,
            expectedFinalStateSha256 = root.getString("expectedFinalStateSha256", ""),
        )
    }

    private fun encodeConfig(cfg: KinematicsExperimentConfig): JsonObject = JsonObject()
        .add("enableOrca", cfg.enableOrca)
        .add("orcaMaxNeighbors", cfg.orcaMaxNeighbors)
        .add("adaptiveOpenWaterNeighbors", cfg.adaptiveOpenWaterNeighbors)
        .add("enableSoftSeparation", cfg.enableSoftSeparation)
        .add("envelopeMode", cfg.envelopeMode.name)
        .add("enableFlowGateCongestion", cfg.enableFlowGateCongestion)
        .add("avoidanceThreads", cfg.avoidanceThreads)

    private fun decodeConfig(obj: JsonObject): KinematicsExperimentConfig = KinematicsExperimentConfig(
        enableOrca = obj.getBoolean("enableOrca", true),
        orcaMaxNeighbors = obj.getInt("orcaMaxNeighbors", KinematicsExperimentConfig.DEFAULT.orcaMaxNeighbors),
        adaptiveOpenWaterNeighbors = obj.getBoolean("adaptiveOpenWaterNeighbors", true),
        enableSoftSeparation = obj.getBoolean("enableSoftSeparation", true),
        envelopeMode = EnvelopeMode.valueOf(obj.getString("envelopeMode", EnvelopeMode.THREE_TIER_PROGRESSIVE.name)),
        enableFlowGateCongestion = obj.getBoolean("enableFlowGateCongestion", true),
        avoidanceThreads = obj.getInt("avoidanceThreads", 1),
    )

    private fun encodeCommand(cmd: MicroReplayCommand): JsonObject = when (cmd) {
        is MicroReplayCommand.Move -> JsonObject()
            .add("kind", "move").add("step", cmd.stepIndex).add("id", cmd.actionId)
            .add("actor", cmd.actorPlayerId).add("unit", cmd.unitId)
            .add("x", cmd.targetX).add("y", cmd.targetY)
        is MicroReplayCommand.GroupMove -> JsonObject()
            .add("kind", "group_move").add("step", cmd.stepIndex).add("id", cmd.actionId)
            .add("actor", cmd.actorPlayerId)
            .add("units", JsonArray().apply { cmd.unitIds.forEach(::add) })
            .add("x", cmd.targetX).add("y", cmd.targetY)
            .add("escort", cmd.cohortEscort)
        is MicroReplayCommand.AttackMove -> JsonObject()
            .add("kind", "attack_move").add("step", cmd.stepIndex).add("id", cmd.actionId)
            .add("actor", cmd.actorPlayerId).add("unit", cmd.unitId)
            .add("x", cmd.targetX).add("y", cmd.targetY)
        is MicroReplayCommand.Build -> JsonObject()
            .add("kind", "build").add("step", cmd.stepIndex).add("id", cmd.actionId)
            .add("actor", cmd.actorPlayerId).add("unit", cmd.unitId)
            .add("buildingType", cmd.buildingTypeId).add("x", cmd.targetX).add("y", cmd.targetY)
            .add("nonce", cmd.buildingNonce)
        is MicroReplayCommand.Produce -> JsonObject()
            .add("kind", "produce").add("step", cmd.stepIndex).add("id", cmd.actionId)
            .add("actor", cmd.actorPlayerId).add("unit", cmd.unitId)
            .add("unitType", cmd.unitTypeId).add("nonce", cmd.unitNonce)
        is MicroReplayCommand.Stop -> JsonObject()
            .add("kind", "stop").add("step", cmd.stepIndex).add("id", cmd.actionId)
            .add("actor", cmd.actorPlayerId).add("unit", cmd.unitId)
        is MicroReplayCommand.HoldPosition -> JsonObject()
            .add("kind", "hold").add("step", cmd.stepIndex).add("id", cmd.actionId)
            .add("actor", cmd.actorPlayerId).add("unit", cmd.unitId)
    }

    private fun decodeCommand(o: JsonObject): MicroReplayCommand {
        val kind = o.getString("kind", "")
        val step = o.getLong("step", 0L)
        val id = o.getString("id", "")
        val actor = o.getString("actor", "")
        return when (kind) {
            "move" -> MicroReplayCommand.Move(step, id, actor, o.getString("unit", ""), o.getDouble("x", 0.0), o.getDouble("y", 0.0))
            "group_move" -> MicroReplayCommand.GroupMove(
                stepIndex = step,
                actionId = id,
                actorPlayerId = actor,
                unitIds = o.get("units").asArray().map { it.asString() },
                targetX = o.getDouble("x", 0.0),
                targetY = o.getDouble("y", 0.0),
                cohortEscort = o.getBoolean("escort", false),
            )
            "attack_move" -> MicroReplayCommand.AttackMove(step, id, actor, o.getString("unit", ""), o.getDouble("x", 0.0), o.getDouble("y", 0.0))
            "build" -> MicroReplayCommand.Build(
                step, id, actor, o.getString("unit", ""), o.getString("buildingType", ""),
                o.getDouble("x", 0.0), o.getDouble("y", 0.0), o.getString("nonce", ""),
            )
            "produce" -> MicroReplayCommand.Produce(
                step, id, actor, o.getString("unit", ""), o.getString("unitType", ""), o.getString("nonce", ""),
            )
            "stop" -> MicroReplayCommand.Stop(step, id, actor, o.getString("unit", ""))
            "hold" -> MicroReplayCommand.HoldPosition(step, id, actor, o.getString("unit", ""))
            else -> throw IllegalArgumentException("Unknown micro-replay command kind '$kind'")
        }
    }
}

/** Deterministic recorder and headless replayer for [MicroReplay]. */
object MicroReplayPlayer {
    fun record(
        scenario: Scenario,
        seed: Int,
        config: KinematicsExperimentConfig,
        totalSteps: Int,
        commands: List<MicroReplayCommand>,
    ): MicroReplay {
        val sorted = commands.sortedBy { it.stepIndex }
        val finalSha = execute(scenario, config, totalSteps, sorted).first
        return MicroReplay(
            scenarioId = scenario.scenarioId,
            seed = seed,
            config = config,
            totalSteps = totalSteps,
            commands = sorted,
            expectedFinalStateSha256 = finalSha,
        )
    }

    fun replayAndVerify(
        replay: MicroReplay,
        scenarioFactory: (seed: Int) -> Scenario,
    ): MicroReplayVerification {
        val scenario = scenarioFactory(replay.seed)
        val (actualSha, applied) = execute(scenario, replay.config, replay.totalSteps, replay.commands)
        return MicroReplayVerification(
            expectedSha256 = replay.expectedFinalStateSha256,
            actualSha256 = actualSha,
            stepsExecuted = replay.totalSteps,
            commandsApplied = applied,
        )
    }

    private fun execute(
        scenario: Scenario,
        config: KinematicsExperimentConfig,
        totalSteps: Int,
        commands: List<MicroReplayCommand>,
    ): Pair<String, Int> {
        val init = SimulationContext.initialize(scenario, config)
        check(init is InitResult.Accepted) { "Micro-replay init rejected: $init" }
        val ctx = init.context
        try {
            val byStep = commands.groupBy { it.stepIndex }
            var applied = 0
            for (s in 0L until totalSteps.toLong()) {
                val stepCmds = byStep[s]
                if (stepCmds != null) {
                    for (cmd in stepCmds) {
                        applyCommand(ctx, cmd)
                        applied++
                    }
                }
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            return ResearchStateHash.simulationStateSha256(ctx) to applied
        } finally {
            ctx.close()
        }
    }

    private fun applyCommand(ctx: SimulationContext, cmd: MicroReplayCommand) {
        when (cmd) {
            is MicroReplayCommand.Move -> {
                ctx.submit(MoveAction(cmd.actionId, cmd.actorPlayerId, cmd.unitId, Position(cmd.targetX, cmd.targetY), ctx.world))
            }
            is MicroReplayCommand.GroupMove -> {
                val target = Position(cmd.targetX, cmd.targetY)
                val plan = ctx.requestGroupMove(cmd.actorPlayerId, cmd.unitIds, target, cmd.cohortEscort)
                for (i in cmd.unitIds.indices) {
                    val uid = cmd.unitIds[i]
                    val action = MoveAction(
                        actionId = "${cmd.actionId}:$i",
                        actorPlayerId = cmd.actorPlayerId,
                        unitId = uid,
                        target = target,
                        world = ctx.world,
                        cohortEscort = cmd.cohortEscort,
                    )
                    val res: ActionResult = if (plan != null) ctx.submitGroupMove(action, plan) else ctx.submit(action)
                    check(res is ActionResult.Accepted || res is ActionResult.Rejected)
                }
            }
            is MicroReplayCommand.AttackMove -> {
                ctx.submit(AttackMoveAction(cmd.actionId, cmd.actorPlayerId, cmd.unitId, Position(cmd.targetX, cmd.targetY), ctx.world))
            }
            is MicroReplayCommand.Build -> {
                ctx.submit(
                    BuildAction(
                        cmd.actionId, cmd.actorPlayerId, cmd.unitId, cmd.buildingTypeId,
                        Position(cmd.targetX, cmd.targetY), cmd.buildingNonce, ctx.world,
                    ),
                )
            }
            is MicroReplayCommand.Produce -> {
                ctx.submit(ProduceAction(cmd.actionId, cmd.actorPlayerId, cmd.unitId, cmd.unitTypeId, cmd.unitNonce, ctx.world))
            }
            is MicroReplayCommand.Stop -> {
                ctx.submit(StopAction(cmd.actionId, cmd.actorPlayerId, cmd.unitId, ctx.world))
            }
            is MicroReplayCommand.HoldPosition -> {
                ctx.submit(HoldPositionAction(cmd.actionId, cmd.actorPlayerId, cmd.unitId, ctx.world))
            }
        }
    }
}
