package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.util.Collections

/**
 * 7-dimensional continuous strategic preference vector S (Phase IX / 3.0 AI Architecture Plan §4).
 * Uses 1.0 as neutral baseline and contains zero unit-ID or coordinate fields.
 */
data class StrategyVector(
    val econ: Double = 1.0,
    val tech: Double = 1.0,
    val fortify: Double = 1.0,
    val tempo: Double = 1.0,
    val flank: Double = 1.0,
    val standoff: Double = 1.0,
    val domainWeights: Map<String, Double> = emptyMap(),
) {
    init {
        require(
            econ.isFinite() && econ >= 0.0 &&
                tech.isFinite() && tech >= 0.0 &&
                fortify.isFinite() && fortify >= 0.0 &&
                tempo.isFinite() && tempo >= 0.0 &&
                flank.isFinite() && flank >= 0.0 &&
                standoff.isFinite() && standoff >= 0.0 &&
                domainWeights.values.all { it.isFinite() && it >= 0.0 },
        ) { "StrategyVector components must be finite and nonnegative" }
    }

    val normalizedDomainWeights: Map<String, Double> =
        if (domainWeights.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(domainWeights))

    fun lerp(target: StrategyVector, t: Double): StrategyVector {
        val alpha = t.coerceIn(0.0, 1.0)
        val keys = if (normalizedDomainWeights.isEmpty() && target.normalizedDomainWeights.isEmpty()) {
            emptySet()
        } else {
            normalizedDomainWeights.keys + target.normalizedDomainWeights.keys
        }
        val mergedDomains = if (keys.isEmpty()) emptyMap() else keys.associateWith { key ->
            val a = normalizedDomainWeights[key] ?: 1.0
            val b = target.normalizedDomainWeights[key] ?: 1.0
            a + (b - a) * alpha
        }
        return StrategyVector(
            econ = econ + (target.econ - econ) * alpha,
            tech = tech + (target.tech - tech) * alpha,
            fortify = fortify + (target.fortify - fortify) * alpha,
            tempo = tempo + (target.tempo - tempo) * alpha,
            flank = flank + (target.flank - flank) * alpha,
            standoff = standoff + (target.standoff - standoff) * alpha,
            domainWeights = mergedDomains,
        )
    }

    companion object {
        val NEUTRAL = StrategyVector()
    }
}

/**
 * Pure continuous one-way narrow channel from the omniscient Director to the fog-isolated
 * tactical AI brain (AI Architecture Plan §1.1).
 *
 * Intentionally omits discrete wave enums (`HOLD`/`POKE`/`ALL_IN`), coordinates, and unit IDs.
 */
data class DirectorDirective(
    val planning: Double = 0.7,
    val micro: Double = 0.6,
    val noise: Double = 0.2,
    val strategy: StrategyVector = StrategyVector.NEUTRAL,
    val overtRatio: Double = 1.0,
) {
    init {
        require(planning.isFinite() && planning in 0.0..1.0) { "planning P must be in [0, 1]" }
        require(micro.isFinite() && micro in 0.0..1.0) { "micro M must be in [0, 1]" }
        require(noise.isFinite() && noise in 0.0..1.0) { "noise N must be in [0, 1]" }
        require(overtRatio.isFinite() && overtRatio in 0.0..1.0) { "overtRatio alpha must be in [0, 1]" }
    }

    companion object {
        val DEFAULT = DirectorDirective()
    }
}

/**
 * Narrow command submission capability scoped to a single [PlayerControl.AI] seat.
 * Never exposes `SimulationContext` or `MapDefinition`.
 */
interface AiCommandSink {
    val world: WorldHandle
    val playerId: String

    fun nextActionId(prefix: String = "ai"): String

    fun submit(action: Action): ActionResult
}

/**
 * Fine-grained escape hatch (1% custom-mod micro hook, AI Architecture Plan §2.1) for deciding
 * when an individual unit triggers custom unit actions without exposing global truth.
 */
fun interface UnitSkillPolicy {
    fun decideAction(observation: PlayerObservation, unit: UnitObservation, sink: AiCommandSink)
}

/**
 * Pluggable seat-level AI brain consuming strictly fog-filtered [PlayerObservation] and
 * submitting ordinary authorized commands through [AiCommandSink] (ENG-P018-004 / ADR-015).
 */
interface AiController {
    val id: String

    fun onMatchStart(playerId: String) = Unit

    fun onDirective(directive: DirectorDirective) = Unit

    fun onStep(observation: PlayerObservation, sink: AiCommandSink)

    fun onMatchEnd() = Unit
}

/**
 * Zero-logic dummy controller backing `IDLE` sandbox dummy seats and Phase VIII AI placeholders
 * before Phase IX tactical AI arrives.
 */
object NoOpAiController : AiController {
    override val id: String = "noop"

    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
}
