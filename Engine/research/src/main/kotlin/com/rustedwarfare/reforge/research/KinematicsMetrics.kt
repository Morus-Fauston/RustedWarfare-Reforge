package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.navigation.KinematicsSafetySnapshot
import com.rustedwarfare.reforge.core.sim.DiagnosticGateLine
import com.rustedwarfare.reforge.core.sim.Observation
import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Dimension 1: step compute latency (microseconds) and 2D/3D LP load. */
data class LatencyMetrics(
    val meanUs: Double,
    val stdUs: Double,
    val p50Us: Double,
    val p95Us: Double,
    val p99Us: Double,
    val ci95Us: Double,
    val totalWallMs: Double,
    val lp2dCount: Long,
    val lp3dFallbackCount: Long,
    val lp3dFallbackRate: Double,
)

/** Dimension 2: fleet arrival progress (`T_50/T_90/T_100`) and dual-lane flow balance. */
data class ThroughputMetrics(
    val totalMobileUnits: Int,
    val arrivedUnits: Int,
    val t50Step: Long?,
    val t90Step: Long?,
    val t100Step: Long?,
    val gateCrossings: Map<String, Int>,
    val dualLaneFlowRatio: Double?,
)

/** Dimension 3: hard safety invariants (`I-1`, `I-2`) and strong-soft shell elastic compression. */
data class SafetyMetrics(
    val terrainPenetrationCount: Long,
    val hardCoreViolationCount: Long,
    val softCompressionSampleCount: Long,
    val softCompressionMean: Double,
    val softCompressionP99: Double,
    val softCompressionMax: Double,
)

/** Dimension 4: motion smoothness (`>=2s` stall rate, linear acceleration Jerk, angular velocity flips). */
data class SmoothnessMetrics(
    val stall2sRate: Double,
    val maxStalled2sUnits: Int,
    val meanLinearJerk: Double,
    val p99LinearJerk: Double,
    val angularFlipRate: Double,
)

/** Complete 4-dimension kinematics evaluation record for one seed run. */
data class KinematicsRunMetrics(
    val experimentId: String,
    val scenarioId: String,
    val configLabel: String,
    val seed: Int,
    val steps: Int,
    val finalStateSha256: String,
    val latency: LatencyMetrics,
    val throughput: ThroughputMetrics,
    val safety: SafetyMetrics,
    val smoothness: SmoothnessMetrics,
) {
    fun toCsvRow(): String = listOf(
        csvEscape(experimentId),
        csvEscape(scenarioId),
        csvEscape(configLabel),
        seed.toString(),
        steps.toString(),
        finalStateSha256.take(16),
        fmt(latency.meanUs, 2),
        fmt(latency.stdUs, 2),
        fmt(latency.p50Us, 2),
        fmt(latency.p95Us, 2),
        fmt(latency.p99Us, 2),
        fmt(latency.ci95Us, 2),
        latency.lp2dCount.toString(),
        latency.lp3dFallbackCount.toString(),
        fmt(latency.lp3dFallbackRate, 6),
        throughput.totalMobileUnits.toString(),
        throughput.arrivedUnits.toString(),
        throughput.t50Step?.toString() ?: "",
        throughput.t90Step?.toString() ?: "",
        throughput.t100Step?.toString() ?: "",
        throughput.dualLaneFlowRatio?.let { fmt(it, 4) } ?: "",
        safety.terrainPenetrationCount.toString(),
        safety.hardCoreViolationCount.toString(),
        fmt(safety.softCompressionMean, 4),
        fmt(safety.softCompressionP99, 4),
        fmt(safety.softCompressionMax, 4),
        fmt(smoothness.stall2sRate, 6),
        smoothness.maxStalled2sUnits.toString(),
        fmt(smoothness.meanLinearJerk, 6),
        fmt(smoothness.p99LinearJerk, 6),
        fmt(smoothness.angularFlipRate, 6),
    ).joinToString(",")

    fun toJsonLine(): String = buildString {
        append("{")
        append("\"experimentId\":\"").append(ResearchStateHash.escapeJson(experimentId)).append("\",")
        append("\"scenarioId\":\"").append(ResearchStateHash.escapeJson(scenarioId)).append("\",")
        append("\"configLabel\":\"").append(ResearchStateHash.escapeJson(configLabel)).append("\",")
        append("\"seed\":").append(seed).append(",")
        append("\"steps\":").append(steps).append(",")
        append("\"finalStateSha256\":\"").append(finalStateSha256).append("\",")
        append("\"latency\":{")
        append("\"meanUs\":").append(fmt(latency.meanUs, 3)).append(",")
        append("\"stdUs\":").append(fmt(latency.stdUs, 3)).append(",")
        append("\"p50Us\":").append(fmt(latency.p50Us, 3)).append(",")
        append("\"p95Us\":").append(fmt(latency.p95Us, 3)).append(",")
        append("\"p99Us\":").append(fmt(latency.p99Us, 3)).append(",")
        append("\"ci95Us\":").append(fmt(latency.ci95Us, 3)).append(",")
        append("\"lp2dCount\":").append(latency.lp2dCount).append(",")
        append("\"lp3dFallbackCount\":").append(latency.lp3dFallbackCount).append(",")
        append("\"lp3dFallbackRate\":").append(fmt(latency.lp3dFallbackRate, 6)).append("},")
        append("\"throughput\":{")
        append("\"totalMobileUnits\":").append(throughput.totalMobileUnits).append(",")
        append("\"arrivedUnits\":").append(throughput.arrivedUnits).append(",")
        append("\"t50Step\":").append(throughput.t50Step?.toString() ?: "null").append(",")
        append("\"t90Step\":").append(throughput.t90Step?.toString() ?: "null").append(",")
        append("\"t100Step\":").append(throughput.t100Step?.toString() ?: "null").append(",")
        append("\"dualLaneFlowRatio\":").append(throughput.dualLaneFlowRatio?.let { fmt(it, 6) } ?: "null").append("},")
        append("\"safety\":{")
        append("\"terrainPenetrationCount\":").append(safety.terrainPenetrationCount).append(",")
        append("\"hardCoreViolationCount\":").append(safety.hardCoreViolationCount).append(",")
        append("\"softCompressionSampleCount\":").append(safety.softCompressionSampleCount).append(",")
        append("\"softCompressionMean\":").append(fmt(safety.softCompressionMean, 6)).append(",")
        append("\"softCompressionP99\":").append(fmt(safety.softCompressionP99, 6)).append(",")
        append("\"softCompressionMax\":").append(fmt(safety.softCompressionMax, 6)).append("},")
        append("\"smoothness\":{")
        append("\"stall2sRate\":").append(fmt(smoothness.stall2sRate, 6)).append(",")
        append("\"maxStalled2sUnits\":").append(smoothness.maxStalled2sUnits).append(",")
        append("\"meanLinearJerk\":").append(fmt(smoothness.meanLinearJerk, 6)).append(",")
        append("\"p99LinearJerk\":").append(fmt(smoothness.p99LinearJerk, 6)).append(",")
        append("\"angularFlipRate\":").append(fmt(smoothness.angularFlipRate, 6)).append("}")
        append("}")
    }

    companion object {
        private fun fmt(value: Double, decimals: Int): String =
            String.format(Locale.US, "%.${decimals}f", if (value.isFinite()) value else 0.0)

        /** RFC 4180 CSV field escaping. */
        internal fun csvEscape(raw: String): String {
            if (raw.none { it == ',' || it == '"' || it == '\n' || it == '\r' }) return raw
            return "\"" + raw.replace("\"", "\"\"") + "\""
        }

        fun csvHeader(): String = listOf(
            "experimentId", "scenarioId", "configLabel", "seed", "steps", "finalSha16",
            "meanUs", "stdUs", "p50Us", "p95Us", "p99Us", "ci95Us",
            "lp2dCount", "lp3dFallbackCount", "lp3dFallbackRate",
            "totalMobileUnits", "arrivedUnits", "t50Step", "t90Step", "t100Step", "dualLaneFlowRatio",
            "terrainPenetrationCount", "hardCoreViolationCount",
            "softCompressionMean", "softCompressionP99", "softCompressionMax",
            "stall2sRate", "maxStalled2sUnits", "meanLinearJerk", "p99LinearJerk", "angularFlipRate",
        ).joinToString(",")
    }
}

/** Multi-seed summary statistics (`mean`, `std`, `ci95`). */
data class ScalarSummary(
    val mean: Double,
    val std: Double,
    val ci95: Double,
) {
    companion object {
        fun of(values: DoubleArray): ScalarSummary {
            if (values.isEmpty()) return ScalarSummary(0.0, 0.0, 0.0)
            var sum = 0.0
            for (v in values) sum += v
            val mean = sum / values.size
            if (values.size == 1) return ScalarSummary(mean, 0.0, 0.0)
            var varSum = 0.0
            for (v in values) {
                val d = v - mean
                varSum += d * d
            }
            val std = sqrt(varSum / (values.size - 1))
            val ci95 = 1.96 * std / sqrt(values.size.toDouble())
            return ScalarSummary(mean, std, ci95)
        }
    }
}

/**
 * Stateful per-step 4-dimension kinematics metrics collector (`ADR-024 §2.4` / `ENG-P027-007`).
 */
class KinematicsMetricsCollector(
    private val totalMobileUnits: Int,
    private val gates: List<DiagnosticGateLine> = emptyList(),
    private val stallWindowSteps: Int = 120,
    private val stallDisplacementThreshold: Double = 12.0,
) {
    private class UnitKinematicHistory(windowSize: Int) {
        val histX = DoubleArray(windowSize)
        val histY = DoubleArray(windowSize)
        var histCount: Int = 0
        var histHead: Int = 0
        var hasEverOrderedMove: Boolean = false
        var hasArrived: Boolean = false
        var prevX: Double = Double.NaN
        var prevY: Double = Double.NaN
        var prevVx: Double = 0.0
        var prevVy: Double = 0.0
        var prevAx: Double = 0.0
        var prevAy: Double = 0.0
        var prevHeading: Double = 0.0
        var prevOmega: Double = 0.0
        var sampleCount: Int = 0
    }

    /**
     * Directional 3-state gate tracker preventing cross-gate contamination and downstream-spawn
     * false positives: unit must be observed strictly upstream of `entryThreshold`, enter the
     * gate's orthogonal band across `entryThreshold`, and then exit past `exitThreshold`.
     */
    private class GateTracker {
        val seenUpstream = HashSet<String>()
        val enteredGate = HashSet<String>()
        val crossedGate = HashSet<String>()
    }

    private val unitHistory = HashMap<String, UnitKinematicHistory>(max(16, totalMobileUnits * 2))
    private val gateTrackers = gates.associate { it.id to GateTracker() }

    private val stepLatenciesUs = ArrayList<Double>(256)
    private var totalWallNanos: Long = 0L

    private var t50Step: Long? = null
    private var t90Step: Long? = null
    private var t100Step: Long? = null
    private var arrivedCount: Int = 0

    private var totalTerrainPenetrations: Long = 0L
    private var totalHardCoreViolations: Long = 0L
    private var totalSoftSamples: Long = 0L
    private var totalSoftSum: Double = 0.0
    private var maxSoftCompression: Double = 0.0
    private val softSamplesReservoir = ArrayList<Double>(512)
    private var softSamplesSeen: Long = 0L
    private val softReservoirRng = Random(RESERVOIR_SEED_SOFT)

    private var totalMovingUnitTicks: Long = 0L
    private var totalStalledUnitTicks: Long = 0L
    private var maxStalled2sUnits: Int = 0

    private var totalJerkSum: Double = 0.0
    private var totalJerkCount: Long = 0L
    private val jerkSamples = ArrayList<Double>(1024)
    private val jerkReservoirRng = Random(RESERVOIR_SEED_JERK)

    private var totalAngularPairs: Long = 0L
    private var totalAngularFlips: Long = 0L

    private var lastLp2dCount: Long = 0L
    private var lastLp3dCount: Long = 0L

    fun recordStep(
        stepDurationNanos: Long,
        obs: Observation,
        safety: KinematicsSafetySnapshot?,
    ) {
        totalWallNanos += stepDurationNanos
        stepLatenciesUs.add(stepDurationNanos / 1_000.0)

        if (safety != null) {
            totalTerrainPenetrations += safety.terrainPenetrationCount
            totalHardCoreViolations += safety.hardCoreViolationCount
            totalSoftSamples += safety.softCompressionSamples
            totalSoftSum += safety.softCompressionSum
            if (safety.softCompressionMax > maxSoftCompression) {
                maxSoftCompression = safety.softCompressionMax
            }
            for (v in safety.softCompressionValues) {
                softSamplesSeen++
                reservoirAdd(softSamplesReservoir, softSamplesSeen, v, softReservoirRng)
            }
            lastLp2dCount = safety.totalLp2dCount
            lastLp3dCount = safety.totalLp3dFallbackCount
        }

        var stalledNow = 0
        var arrivedNow = 0
        for (u in obs.units) {
            if (!u.alive) continue
            val h = unitHistory.getOrPut(u.unitId) { UnitKinematicHistory(stallWindowSteps) }
            val hasMove = u.moveTarget != null
            if (hasMove) {
                h.hasEverOrderedMove = true
                h.hasArrived = false
            } else if (h.hasEverOrderedMove) {
                h.hasArrived = true
            }
            if (h.hasArrived) arrivedNow++

            val slideVel = u.flightPose?.velocity ?: u.hoverPose?.velocity
            val vx: Double
            val vy: Double
            if (slideVel != null) {
                vx = slideVel.x
                vy = slideVel.y
            } else {
                val rad = Math.toRadians(u.heading)
                vx = sin(rad) * u.speed
                vy = -cos(rad) * u.speed
            }

            if (h.sampleCount >= 1) {
                val ax = vx - h.prevVx
                val ay = vy - h.prevVy
                if (h.sampleCount >= 2 && (hasMove || abs(u.speed) > 1e-4 || hypot(vx, vy) > 1e-4)) {
                    val jerk = hypot(ax - h.prevAx, ay - h.prevAy)
                    totalJerkSum += jerk
                    totalJerkCount++
                    reservoirAdd(jerkSamples, totalJerkCount, jerk, jerkReservoirRng)
                }
                val omega = angleDifferenceDeg(u.heading, h.prevHeading)
                if (h.sampleCount >= 2 && hasMove && abs(h.prevOmega) > 1.0 && abs(omega) > 1.0) {
                    totalAngularPairs++
                    if (omega * h.prevOmega < 0.0) totalAngularFlips++
                }
                h.prevAx = ax
                h.prevAy = ay
                h.prevOmega = omega
            }
            h.prevVx = vx
            h.prevVy = vy
            h.prevHeading = u.heading
            h.sampleCount++

            if (hasMove) {
                totalMovingUnitTicks++
                if (h.histCount >= stallWindowSteps) {
                    val oldIdx = h.histHead
                    val disp = hypot(u.position.x - h.histX[oldIdx], u.position.y - h.histY[oldIdx])
                    if (disp < stallDisplacementThreshold) {
                        stalledNow++
                        totalStalledUnitTicks++
                    }
                }
                h.histX[h.histHead] = u.position.x
                h.histY[h.histHead] = u.position.y
                h.histHead = (h.histHead + 1) % stallWindowSteps
                if (h.histCount < stallWindowSteps) h.histCount++
            } else {
                h.histCount = 0
                h.histHead = 0
            }

            recordGateCrossings(u.unitId, u.position.x, u.position.y, h.prevX, h.prevY)
            h.prevX = u.position.x
            h.prevY = u.position.y
        }

        if (stalledNow > maxStalled2sUnits) maxStalled2sUnits = stalledNow
        arrivedCount = arrivedNow
        if (totalMobileUnits > 0) {
            val step = obs.stepIndex
            if (t50Step == null && arrivedNow * 2 >= totalMobileUnits) t50Step = step
            if (t90Step == null && arrivedNow * 10 >= totalMobileUnits * 9) t90Step = step
            if (t100Step == null && arrivedNow >= totalMobileUnits) t100Step = step
        }
    }

    private fun recordGateCrossings(unitId: String, x: Double, y: Double, prevX: Double, prevY: Double) {
        for (g in gates) {
            val tracker = gateTrackers.getValue(g.id)
            if (unitId in tracker.crossedGate) continue
            val primary = if (g.axisX) x else y
            val ortho = if (g.axisX) y else x
            val inOrtho = ortho in g.minOrtho..g.maxOrtho
            val strictlyUpstream = if (g.positiveDirection) primary < g.entryThreshold else primary > g.entryThreshold
            if (strictlyUpstream) {
                tracker.seenUpstream.add(unitId)
                continue
            }
            if (unitId !in tracker.seenUpstream) continue
            val pastEntry = if (g.positiveDirection) primary >= g.entryThreshold else primary <= g.entryThreshold
            val pastExit = if (g.positiveDirection) primary >= g.exitThreshold else primary <= g.exitThreshold
            // Normal multi-tick passage: unit must actually traverse the throat band [entryThreshold, exitThreshold)
            // inside the gate's orthogonal span before exiting downstream (prevents downstream cross-gate drift).
            if (inOrtho && pastEntry && !pastExit) {
                tracker.enteredGate.add(unitId)
            } else if (inOrtho && pastExit && prevX.isFinite() && prevY.isFinite()) {
                // Single-tick fast jump straight across a narrow gate throat while aligned in the gate span.
                val prevPrimary = if (g.axisX) prevX else prevY
                val prevOrtho = if (g.axisX) prevY else prevX
                val prevUpstream = if (g.positiveDirection) prevPrimary < g.entryThreshold else prevPrimary > g.entryThreshold
                if (prevUpstream && prevOrtho in g.minOrtho..g.maxOrtho) {
                    tracker.enteredGate.add(unitId)
                }
            }
            if (unitId in tracker.enteredGate && pastExit) {
                tracker.crossedGate.add(unitId)
            }
        }
    }

    fun finish(
        experimentId: String,
        scenarioId: String,
        configLabel: String,
        seed: Int,
        steps: Int,
        finalStateSha256: String,
    ): KinematicsRunMetrics {
        val latArr = DoubleArray(stepLatenciesUs.size) { stepLatenciesUs[it] }
        val latSummary = ScalarSummary.of(latArr)
        val latSorted = latArr.copyOf().also { it.sort() }
        val lp3dRate = if (lastLp2dCount > 0L) lastLp3dCount.toDouble() / lastLp2dCount.toDouble() else 0.0

        val gateCounts = gates.associate { it.id to gateTrackers.getValue(it.id).crossedGate.size }
        val dualLaneRatio = if (gates.size >= 2) {
            val c0 = gateCounts.getValue(gates[0].id)
            val c1 = gateCounts.getValue(gates[1].id)
            val hi = max(c0, c1)
            val lo = min(c0, c1)
            if (hi > 0) lo.toDouble() / hi.toDouble() else 1.0
        } else {
            null
        }

        val softSorted = DoubleArray(softSamplesReservoir.size) { softSamplesReservoir[it] }.also { it.sort() }
        val jerkSorted = DoubleArray(jerkSamples.size) { jerkSamples[it] }.also { it.sort() }

        return KinematicsRunMetrics(
            experimentId = experimentId,
            scenarioId = scenarioId,
            configLabel = configLabel,
            seed = seed,
            steps = steps,
            finalStateSha256 = finalStateSha256,
            latency = LatencyMetrics(
                meanUs = latSummary.mean,
                stdUs = latSummary.std,
                p50Us = percentileSorted(latSorted, 0.50),
                p95Us = percentileSorted(latSorted, 0.95),
                p99Us = percentileSorted(latSorted, 0.99),
                ci95Us = latSummary.ci95,
                totalWallMs = totalWallNanos / 1_000_000.0,
                lp2dCount = lastLp2dCount,
                lp3dFallbackCount = lastLp3dCount,
                lp3dFallbackRate = lp3dRate,
            ),
            throughput = ThroughputMetrics(
                totalMobileUnits = totalMobileUnits,
                arrivedUnits = arrivedCount,
                t50Step = t50Step,
                t90Step = t90Step,
                t100Step = t100Step,
                gateCrossings = gateCounts,
                dualLaneFlowRatio = dualLaneRatio,
            ),
            safety = SafetyMetrics(
                terrainPenetrationCount = totalTerrainPenetrations,
                hardCoreViolationCount = totalHardCoreViolations,
                softCompressionSampleCount = totalSoftSamples,
                softCompressionMean = if (totalSoftSamples > 0L) totalSoftSum / totalSoftSamples.toDouble() else 0.0,
                softCompressionP99 = percentileSorted(softSorted, 0.99),
                softCompressionMax = maxSoftCompression,
            ),
            smoothness = SmoothnessMetrics(
                stall2sRate = if (totalMovingUnitTicks > 0L) totalStalledUnitTicks.toDouble() / totalMovingUnitTicks.toDouble() else 0.0,
                maxStalled2sUnits = maxStalled2sUnits,
                meanLinearJerk = if (totalJerkCount > 0L) totalJerkSum / totalJerkCount.toDouble() else 0.0,
                p99LinearJerk = percentileSorted(jerkSorted, 0.99),
                angularFlipRate = if (totalAngularPairs > 0L) totalAngularFlips.toDouble() / totalAngularPairs.toDouble() else 0.0,
            ),
        )
    }

    companion object {
        private const val MAX_RESERVOIR_SAMPLES: Int = 200_000
        private const val RESERVOIR_SEED_SOFT: Long = 0x5257_5245_0001L
        private const val RESERVOIR_SEED_JERK: Long = 0x5257_5245_0002L

        /** Deterministic Algorithm R reservoir sampling keeping bounded unbiased percentile estimates. */
        private fun reservoirAdd(buf: ArrayList<Double>, seenCount: Long, value: Double, rng: Random) {
            if (buf.size < MAX_RESERVOIR_SAMPLES) {
                buf.add(value)
                return
            }
            val replaceIdx = (abs(rng.nextLong()) % seenCount).toInt()
            if (replaceIdx < MAX_RESERVOIR_SAMPLES) {
                buf[replaceIdx] = value
            }
        }

        private fun angleDifferenceDeg(targetDeg: Double, currentDeg: Double): Double {
            var diff = (targetDeg - currentDeg) % 360.0
            if (diff > 180.0) diff -= 360.0
            if (diff <= -180.0) diff += 360.0
            return diff
        }

        fun percentileSorted(sorted: DoubleArray, p: Double): Double {
            if (sorted.isEmpty()) return 0.0
            val idx = ((sorted.size - 1) * p.coerceIn(0.0, 1.0)).toInt().coerceIn(0, sorted.size - 1)
            return sorted[idx]
        }
    }
}
