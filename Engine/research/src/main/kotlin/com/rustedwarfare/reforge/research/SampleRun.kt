package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SimulationContext
import java.nio.file.Files
import java.nio.file.Path
import org.hjson.JsonObject

/** A closed set of reproducible, host-only experiments. No resource paths or executable callbacks from JSON. */
internal class SampleRun(
    scene: String,
    configuration: String,
    private val seed: Int,
    steps: Int,
    round: Int,
) {
    var calls = 0
        private set

    private val scenario = when (scene) {
        "coast" -> RwreBenchV1.buildScenario(RwreBenchV1.NAV_ISLAND_CHANNEL, seed)
        "gates" -> RwreBenchV1.buildScenario(RwreBenchV1.NAV_DUAL_GATE, seed)
        "open" -> RwreBenchV1.buildScenario(RwreBenchV1.NAV_DUAL_GATE, seed).copy(
            scenarioId = "open-march", map = RwreBenchV1.buildProceduralMap(48, 32),
        )
        else -> error("Unknown scene: $scene")
    }
    private val git = ExperimentManifest.resolveGitSha()
    private val spec = KinematicsExperimentSpec(
        experimentId = "march/$scene/$round",
        configLabel = configuration,
        seeds = listOf(seed),
        steps = steps,
        config = when (configuration) {
            "default", "delegate" -> KinematicsExperimentConfig.DEFAULT
            "soft" -> KinematicsExperimentConfig.SOFT_ONLY
            else -> error("Unknown configuration: $configuration")
        },
        policyName = if (configuration == "delegate") "delegate" else "builtin",
        localAvoidancePolicy = if (configuration == "delegate") LocalAvoidancePolicy {
            calls++
            LocalAvoidancePolicy.DEFAULT.computeVelocity(it)
        } else null,
        gates = if (scene == "gates") listOf(
            DiagnosticGateLine("north", true, 460.0, 500.0, 160.0, 220.0),
            DiagnosticGateLine("south", true, 460.0, 500.0, 380.0, 500.0),
        ) else emptyList(),
        provenance = RunProvenance(listOf(scene), listOf("core", scene), emptyMap()),
    )

    init {
        require(round >= 0)
        require(scenario.combatContract?.worldSeed == seed)
    }

    fun describe(): JsonObject {
        val init = SimulationContext.initialize(scenario, spec.config)
        check(init is InitResult.Accepted)
        val ctx = init.context
        return try {
            ctx.setLocalAvoidancePolicy(spec.localAvoidancePolicy)
            RunInputs(spec, scenario, ctx, git, 0, seed, "none declared", trace = true).receipt
        } finally {
            ctx.close()
        }
    }

    fun execute(output: Path): KinematicsBatchResult {
        Files.createDirectory(output)
        return KinematicsExperimentRunner.runBatch(
            spec, { scenario }, { ctx ->
                for (unit in scenario.units.filter { it.ownerPlayerId == "p1" }) {
                    val target = Position(720.0, unit.position.y)
                    val result = ctx.submit(MoveAction("march-" + unit.unitId, "p1", unit.unitId, target, ctx.world))
                    check(result is ActionResult.Accepted) { result }
                }
            }, outputDir = output, traceDirectory = output, gitSha = git,
        )
    }
}

/** Only an explicit host launch can grant a single, create-new destination. */
class SampleSession(private val output: Path?) {
    fun handle(request: JsonObject): String {
        val keys = setOf("op", "scene", "configuration", "seed", "steps", "round")
        require(request.names().size == keys.size && request.names().toSet() == keys)
        fun integer(key: String): Int {
            val value = request[key]
            require(value.isNumber && value.asDouble() == value.asInt().toDouble()) { "Invalid $key" }
            return value.asInt()
        }
        val sample = SampleRun(
            request["scene"].asString(), request["configuration"].asString(),
            integer("seed"), integer("steps"), integer("round"),
        )
        val receipt = if (output == null) sample.describe() else sample.execute(output).manifest.matchInputs.single()
        return JsonObject().add("ok", true).add("input", receipt).add("calls", sample.calls).toString()
    }
}
