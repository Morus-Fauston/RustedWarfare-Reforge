package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.core.sim.replay.ReplayHeader
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.Stringify
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow

internal enum class DirectorTransitionMode(val wireName: String) {
    SPLINE("spline"),
    CUT("cut"),
    HOLD("hold"),
    ;

    fun next(): DirectorTransitionMode = when (this) {
        SPLINE -> CUT
        CUT -> HOLD
        HOLD -> SPLINE
    }

    companion object {
        fun fromWire(raw: String?): DirectorTransitionMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "spline", null, "" -> SPLINE
            "cut" -> CUT
            "hold" -> HOLD
            else -> throw IllegalArgumentException("Unknown director transitionMode: '$raw'")
        }
    }
}

internal data class DirectorKeyframe(
    val stepIndex: Long,
    val worldId: String,
    val x: Double,
    val y: Double,
    val zoom: Double,
    val transitionMode: DirectorTransitionMode = DirectorTransitionMode.SPLINE,
) {
    init {
        require(stepIndex >= 0L) { "Negative keyframe stepIndex: $stepIndex" }
        require(worldId.isNotBlank()) { "Blank keyframe worldId" }
        require(x.isFinite() && y.isFinite()) { "Non-finite keyframe coordinates ($x, $y)" }
        require(zoom.isFinite() && zoom in MIN_ZOOM..MAX_ZOOM) { "Invalid keyframe zoom: $zoom" }
    }

    companion object {
        const val MIN_ZOOM: Double = 0.05
        const val MAX_ZOOM: Double = 20.0
    }
}

internal data class DirectorCameraPose(
    val worldId: String,
    val x: Double,
    val y: Double,
    val zoom: Double,
    val hardCut: Boolean,
)

/**
 * Zero-pollution `.cam.json` sidecar director track with step-time $C^1$-continuous Centripetal
 * Catmull-Rom ($\alpha = 0.5$) interpolation over `(x, y, ln(zoom))` in precomputed Cubic Hermite
 * form with Bernstein-Bezier convex-hull boundary-feasible shared tangents and `spline | cut | hold`
 * transitions. Never modifies or re-signs the companion `.rwrereplay` binary file.
 */
internal class ReplayDirectorTrack(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val replayFingerprint: String? = null,
    keyframes: List<DirectorKeyframe> = emptyList(),
    val mapContentHash: String? = null,
    val replayLastStep: Long? = null,
) {
    private class CompiledSplineChain(
        val steps: DoubleArray,
        val knots: DoubleArray,
        val knotSlopes: DoubleArray,
        val xs: DoubleArray,
        val ys: DoubleArray,
        val zs: DoubleArray,
        val mx: DoubleArray,
        val my: DoubleArray,
        val mz: DoubleArray,
    )

    private class EvaluationPlan(
        val stepIndices: LongArray,
        val segmentChains: Array<CompiledSplineChain?>,
        val segmentLocalIndex: IntArray,
    )

    val keyframes: List<DirectorKeyframe> = keyframes.sortedBy { it.stepIndex }
    private val planBuildCounter = AtomicInteger(0)
    internal val splinePlanBuildCountForTest: Int get() = planBuildCounter.get()
    private val evaluationPlan: EvaluationPlan by lazy(LazyThreadSafetyMode.PUBLICATION) {
        planBuildCounter.incrementAndGet()
        buildEvaluationPlan()
    }

    init {
        require(formatVersion == CURRENT_FORMAT_VERSION) { "Unsupported .cam.json formatVersion: $formatVersion" }
        require(this.keyframes.size <= MAX_KEYFRAMES) { "Too many director keyframes: ${this.keyframes.size}" }
        if (replayLastStep != null) {
            require(replayLastStep >= 0L) { "Negative replayLastStep: $replayLastStep" }
            require(this.keyframes.all { it.stepIndex <= replayLastStep }) {
                "Keyframe stepIndex exceeds replayLastStep ($replayLastStep)"
            }
        }
        for (i in 1 until this.keyframes.size) {
            require(this.keyframes[i].stepIndex > this.keyframes[i - 1].stepIndex) {
                "Duplicate keyframe stepIndex: ${this.keyframes[i].stepIndex}"
            }
        }
    }

    val isEmpty: Boolean get() = keyframes.isEmpty()

    fun keyframeAt(stepIndex: Long): DirectorKeyframe? =
        keyframes.firstOrNull { it.stepIndex == stepIndex }

    fun previousKeyframeBefore(stepIndex: Long): DirectorKeyframe? =
        keyframes.lastOrNull { it.stepIndex < stepIndex }

    fun nextKeyframeAfter(stepIndex: Long): DirectorKeyframe? =
        keyframes.firstOrNull { it.stepIndex > stepIndex }

    fun upsert(kf: DirectorKeyframe): ReplayDirectorTrack {
        val next = keyframes.filterNot { it.stepIndex == kf.stepIndex } + kf
        return ReplayDirectorTrack(formatVersion, replayFingerprint, next, mapContentHash, replayLastStep)
    }

    fun removeAtStep(stepIndex: Long): ReplayDirectorTrack {
        if (keyframes.none { it.stepIndex == stepIndex }) return this
        return ReplayDirectorTrack(
            formatVersion,
            replayFingerprint,
            keyframes.filterNot { it.stepIndex == stepIndex },
            mapContentHash,
            replayLastStep,
        )
    }

    fun setModeAtStep(stepIndex: Long, mode: DirectorTransitionMode): ReplayDirectorTrack {
        val existing = keyframeAt(stepIndex) ?: return this
        if (existing.transitionMode == mode) return this
        return upsert(existing.copy(transitionMode = mode))
    }

    fun withReplayBinding(header: ReplayHeader, replayContentSha256: String): ReplayDirectorTrack = ReplayDirectorTrack(
        formatVersion = formatVersion,
        replayFingerprint = pairingFingerprint(header, replayContentSha256),
        keyframes = keyframes,
        mapContentHash = header.terrainHash,
        replayLastStep = header.lastStep,
    )

    fun withReplayBinding(tape: ReplayTape): ReplayDirectorTrack =
        withReplayBinding(tape.header, tape.contentDigestSha256())

    fun withReplayBinding(
        replayFile: Path,
        header: ReplayHeader = ReplayTape.scanHeader(replayFile),
    ): ReplayDirectorTrack = withReplayBinding(header, ReplayTape.contentDigestSha256(replayFile))

    fun validateAgainstReplay(
        replayFile: Path,
        header: ReplayHeader? = null,
        knownWorldIds: Set<String>? = null,
        replayContentDigest: String? = null,
        firstSeekStep: Long? = null,
    ) {
        require(!replayFingerprint.isNullOrBlank()) {
            "Director sidecar is missing required replayFingerprint"
        }
        require(!mapContentHash.isNullOrBlank()) {
            "Director sidecar is missing required mapContentHash"
        }
        val boundLastStep = requireNotNull(replayLastStep) {
            "Director sidecar is missing required replayLastStep"
        }
        val resolvedHeader = header ?: ReplayTape.scanHeader(replayFile)
        val resolvedDigest = replayContentDigest ?: ReplayTape.contentDigestSha256(replayFile)
        require(mapContentHash == resolvedHeader.terrainHash) {
            "Director sidecar mapContentHash mismatch"
        }
        require(boundLastStep == resolvedHeader.lastStep) {
            "Director sidecar replayLastStep ($boundLastStep) mismatches replay (${resolvedHeader.lastStep})"
        }
        require(replayFingerprint == pairingFingerprint(resolvedHeader, resolvedDigest)) {
            "Director sidecar replayFingerprint does not match target replay content"
        }
        val loadedTape = if (knownWorldIds == null || firstSeekStep == null) {
            ReplayArchive.load(replayFile)
        } else {
            null
        }
        val resolvedFirstSeekStep = firstSeekStep ?: loadedTape!!.firstSeekStep
        require(resolvedFirstSeekStep in 0L..resolvedHeader.lastStep) {
            "Invalid replay playable range $resolvedFirstSeekStep..${resolvedHeader.lastStep}"
        }
        for (kf in keyframes) {
            require(kf.stepIndex in resolvedFirstSeekStep..resolvedHeader.lastStep) {
                "Director keyframe step ${kf.stepIndex} outside playable range $resolvedFirstSeekStep..${resolvedHeader.lastStep}"
            }
        }
        val validWorlds = knownWorldIds ?: loadedTape!!.inspectWorldIds()
        for (kf in keyframes) {
            require(kf.worldId in validWorlds) {
                "Director keyframe references unknown worldId '${kf.worldId}' (valid: $validWorlds)"
            }
        }
    }

    private fun isActiveSplineSegment(segIndex: Int): Boolean {
        val k1 = keyframes[segIndex]
        val k2 = keyframes[segIndex + 1]
        return k1.transitionMode != DirectorTransitionMode.HOLD &&
            k2.transitionMode != DirectorTransitionMode.CUT &&
            k1.worldId == k2.worldId
    }

    private fun buildEvaluationPlan(): EvaluationPlan {
        val n = keyframes.size
        val stepIndices = LongArray(n) { keyframes[it].stepIndex }
        val segCount = (n - 1).coerceAtLeast(0)
        val segmentChains = arrayOfNulls<CompiledSplineChain>(segCount)
        val segmentLocalIndex = IntArray(segCount)
        var seg = 0
        while (seg < segCount) {
            if (!isActiveSplineSegment(seg)) {
                seg++
                continue
            }
            val chainStart = seg
            var chainEnd = seg + 1
            while (chainEnd < segCount &&
                keyframes[chainEnd].transitionMode == DirectorTransitionMode.SPLINE &&
                isActiveSplineSegment(chainEnd)
            ) {
                chainEnd++
            }
            // Active spline sub-chain spans keyframe indices [chainStart..chainEnd] inclusive.
            val chainLen = chainEnd - chainStart + 1
            if (chainLen >= 3) {
                val steps = DoubleArray(chainLen)
                val xs = DoubleArray(chainLen)
                val ys = DoubleArray(chainLen)
                val zs = DoubleArray(chainLen)
                for (j in 0 until chainLen) {
                    val kf = keyframes[chainStart + j]
                    steps[j] = kf.stepIndex.toDouble()
                    xs[j] = safeCoord(kf.x)
                    ys[j] = safeCoord(kf.y)
                    zs[j] = ln(kf.zoom).coerceIn(MIN_LOG_ZOOM, MAX_LOG_ZOOM)
                }
                val knots = DoubleArray(chainLen)
                for (j in 0 until chainLen - 1) {
                    knots[j + 1] = knots[j] + centripetalKnotDelta(xs[j], ys[j], zs[j], xs[j + 1], ys[j + 1], zs[j + 1])
                }
                val knotSlopes = computeMonotoneKnotSlopes(steps, knots)
                val mx = computeBezierFeasibleSlopes(xs, knots, -MAX_CAMERA_COORDINATE, MAX_CAMERA_COORDINATE)
                val my = computeBezierFeasibleSlopes(ys, knots, -MAX_CAMERA_COORDINATE, MAX_CAMERA_COORDINATE)
                val mz = computeBezierFeasibleSlopes(zs, knots, MIN_LOG_ZOOM, MAX_LOG_ZOOM)
                val compiled = CompiledSplineChain(steps, knots, knotSlopes, xs, ys, zs, mx, my, mz)
                for (sIdx in chainStart until chainEnd) {
                    segmentChains[sIdx] = compiled
                    segmentLocalIndex[sIdx] = sIdx - chainStart
                }
            }
            seg = chainEnd
        }
        return EvaluationPlan(stepIndices, segmentChains, segmentLocalIndex)
    }

    /**
     * Evaluates the camera pose at [stepPosition] in `O(log N)` time with zero per-call array allocations:
     * - `hold`: keeps `k1`'s bounded `(worldId, x, y, zoom)` stationary until `k2.stepIndex`;
     * - `cut` or cross-`worldId` boundary (`k1.worldId != k2.worldId`): stays on `k1` prior to
     *   `k2.stepIndex` and hard-cuts immediately upon reaching `k2.stepIndex`;
     * - `spline`: precomputed Centripetal Catmull-Rom ($\alpha = 0.5$) in Cubic Hermite form with
     *   Bernstein-Bezier boundary-feasible shared tangents so $(dx/d\text{step}, dy/d\text{step}, d\ln(\text{zoom})/d\text{step})$
     *   remain strictly $C^1$-continuous even when interior keyframes touch `MIN_ZOOM` / `MAX_ZOOM`.
     */
    fun evaluate(stepPosition: Double): DirectorCameraPose? {
        if (keyframes.isEmpty() || !stepPosition.isFinite()) return null
        val first = keyframes.first()
        if (keyframes.size == 1 || stepPosition <= first.stepIndex.toDouble()) {
            return safePose(first.worldId, first.x, first.y, first.zoom, hardCut = false)
        }
        val last = keyframes.last()
        if (stepPosition >= last.stepIndex.toDouble()) {
            val prev = keyframes[keyframes.lastIndex - 1]
            val cutAtLast = last.transitionMode == DirectorTransitionMode.CUT || prev.worldId != last.worldId
            return safePose(
                last.worldId,
                last.x,
                last.y,
                last.zoom,
                hardCut = cutAtLast && stepPosition == last.stepIndex.toDouble(),
            )
        }

        val plan = evaluationPlan
        val floorLong = stepPosition.toLong()
        val rawIdx = plan.stepIndices.binarySearch(floorLong)
        var i1 = if (rawIdx >= 0) rawIdx else (-rawIdx - 2).coerceAtLeast(0)
        while (i1 + 1 < keyframes.size && keyframes[i1 + 1].stepIndex.toDouble() <= stepPosition) {
            i1++
        }
        while (i1 > 0 && keyframes[i1].stepIndex.toDouble() > stepPosition) {
            i1--
        }
        val i2 = (i1 + 1).coerceAtMost(keyframes.lastIndex)
        val k1 = keyframes[i1]
        val k2 = keyframes[i2]

        if (stepPosition == k1.stepIndex.toDouble()) {
            val hardCut = i1 > 0 && (k1.transitionMode == DirectorTransitionMode.CUT || keyframes[i1 - 1].worldId != k1.worldId)
            return safePose(k1.worldId, k1.x, k1.y, k1.zoom, hardCut = hardCut)
        }

        if (!isActiveSplineSegment(i1)) {
            return safePose(k1.worldId, k1.x, k1.y, k1.zoom, hardCut = false)
        }

        val span = (k2.stepIndex - k1.stepIndex).toDouble().coerceAtLeast(1.0)
        val s = ((stepPosition - k1.stepIndex.toDouble()) / span).coerceIn(0.0, 1.0)
        val compiled = plan.segmentChains[i1]
        if (compiled == null) {
            // Isolated 2-keyframe spline segment: smoothstep over (x, y, ln(zoom)).
            val x1 = safeCoord(k1.x); val y1 = safeCoord(k1.y); val z1 = ln(k1.zoom)
            val x2 = safeCoord(k2.x); val y2 = safeCoord(k2.y); val z2 = ln(k2.zoom)
            val u = s * s * (3.0 - 2.0 * s)
            val ix = (1.0 - u) * x1 + u * x2
            val iy = (1.0 - u) * y1 + u * y2
            val iz = (1.0 - u) * z1 + u * z2
            return safePose(k1.worldId, ix, iy, exp(iz), hardCut = false)
        }

        val localIdx = plan.segmentLocalIndex[i1]
        val t1 = compiled.knots[localIdx]
        val t2 = compiled.knots[localIdx + 1]
        val t = evalCubicHermite(
            y0 = t1,
            y1 = t2,
            m0 = compiled.knotSlopes[localIdx],
            m1 = compiled.knotSlopes[localIdx + 1],
            h = span,
            s = s,
        ).coerceIn(t1, t2)
        val ht = (t2 - t1).coerceAtLeast(KNOT_EPSILON)
        val u = ((t - t1) / ht).coerceIn(0.0, 1.0)

        val cx = evalCubicHermite(
            compiled.xs[localIdx], compiled.xs[localIdx + 1],
            compiled.mx[localIdx], compiled.mx[localIdx + 1],
            ht, u,
        )
        val cy = evalCubicHermite(
            compiled.ys[localIdx], compiled.ys[localIdx + 1],
            compiled.my[localIdx], compiled.my[localIdx + 1],
            ht, u,
        )
        val cz = evalCubicHermite(
            compiled.zs[localIdx], compiled.zs[localIdx + 1],
            compiled.mz[localIdx], compiled.mz[localIdx + 1],
            ht, u,
        ).coerceIn(MIN_LOG_ZOOM, MAX_LOG_ZOOM)
        return safePose(k1.worldId, cx, cy, exp(cz), hardCut = false)
    }

    fun encodeJson(): String {
        val root = JsonObject().add("formatVersion", formatVersion)
        if (!replayFingerprint.isNullOrBlank()) {
            root.add("replayFingerprint", replayFingerprint)
        }
        if (!mapContentHash.isNullOrBlank()) {
            root.add("mapContentHash", mapContentHash)
        }
        if (replayLastStep != null) {
            root.add("replayLastStep", replayLastStep)
        }
        val arr = JsonArray()
        for (kf in keyframes) {
            arr.add(
                JsonObject()
                    .add("stepIndex", kf.stepIndex)
                    .add("worldId", kf.worldId)
                    .add("x", kf.x)
                    .add("y", kf.y)
                    .add("zoom", kf.zoom)
                    .add("transitionMode", kf.transitionMode.wireName),
            )
        }
        root.add("keyframes", arr)
        return root.toString(Stringify.FORMATTED)
    }

    override fun equals(other: Any?): Boolean =
        other is ReplayDirectorTrack &&
            formatVersion == other.formatVersion &&
            replayFingerprint == other.replayFingerprint &&
            mapContentHash == other.mapContentHash &&
            replayLastStep == other.replayLastStep &&
            keyframes == other.keyframes

    override fun hashCode(): Int {
        var r = formatVersion
        r = 31 * r + (replayFingerprint?.hashCode() ?: 0)
        r = 31 * r + (mapContentHash?.hashCode() ?: 0)
        r = 31 * r + (replayLastStep?.hashCode() ?: 0)
        r = 31 * r + keyframes.hashCode()
        return r
    }

    companion object {
        const val CURRENT_FORMAT_VERSION: Int = 1
        const val MAX_KEYFRAMES: Int = 10_000
        const val MAX_SIDECAR_BYTES: Int = 4 * 1024 * 1024
        const val MAX_CAMERA_COORDINATE: Double = 1.0e7
        private const val CENTRIPETAL_ALPHA: Double = 0.5
        private const val ZOOM_METRIC_WEIGHT: Double = 200.0
        private const val KNOT_EPSILON: Double = 1e-4
        private val MIN_LOG_ZOOM: Double = ln(DirectorKeyframe.MIN_ZOOM)
        private val MAX_LOG_ZOOM: Double = ln(DirectorKeyframe.MAX_ZOOM)
        private val HEX_64_PATTERN = Regex("[0-9a-f]{64}")

        val EMPTY: ReplayDirectorTrack = ReplayDirectorTrack()

        fun pairingFingerprint(header: ReplayHeader, replayContentSha256: String): String {
            val normalizedDigest = replayContentSha256.trim().lowercase(Locale.ROOT)
            require(HEX_64_PATTERN.matches(normalizedDigest)) {
                "Invalid replayContentSha256 digest"
            }
            val raw = "RWRE-CAM-PAIR-V2|${header.identity.mapId}|${header.terrainHash}|${header.seed}|${header.lastStep}|$normalizedDigest"
            return MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        fun pairingFingerprint(tape: ReplayTape): String =
            pairingFingerprint(tape.header, tape.contentDigestSha256())

        fun pairingFingerprint(
            replayFile: Path,
            header: ReplayHeader = ReplayTape.scanHeader(replayFile),
        ): String = pairingFingerprint(header, ReplayTape.contentDigestSha256(replayFile))

        internal fun safeCoord(value: Double): Double =
            if (value.isNaN()) 0.0 else value.coerceIn(-MAX_CAMERA_COORDINATE, MAX_CAMERA_COORDINATE)

        private fun safePose(
            worldId: String,
            rawX: Double,
            rawY: Double,
            rawZoom: Double,
            hardCut: Boolean,
        ): DirectorCameraPose {
            val x = safeCoord(rawX)
            val y = safeCoord(rawY)
            val zoom = if (rawZoom.isFinite()) {
                rawZoom.coerceIn(DirectorKeyframe.MIN_ZOOM, DirectorKeyframe.MAX_ZOOM)
            } else {
                1.0
            }
            return DirectorCameraPose(worldId, x, y, zoom, hardCut)
        }

        private fun centripetalKnotDelta(
            ax: Double, ay: Double, az: Double,
            bx: Double, by: Double, bz: Double,
        ): Double {
            val dx = bx - ax
            val dy = by - ay
            val dz = (bz - az) * ZOOM_METRIC_WEIGHT
            val dist = hypot(hypot(dx, dy), dz)
            if (!dist.isFinite() || dist <= 0.0) return KNOT_EPSILON
            return dist.pow(CENTRIPETAL_ALPHA).coerceAtLeast(KNOT_EPSILON)
        }

        /**
         * Computes nonuniform Catmull-Rom nodal derivatives $m_j = dp/dt|_{t_j}$ and projects each
         * shared nodal tangent onto the Bernstein-Bezier convex-hull feasibility interval
         * $[L_j, U_j]$ (`0 in [L_j, U_j]`) so every cubic segment stays strictly within `[lo, hi]`
         * without post-hoc clamping corners.
         */
        private fun computeBezierFeasibleSlopes(
            vals: DoubleArray,
            knots: DoubleArray,
            lo: Double,
            hi: Double,
        ): DoubleArray {
            val n = vals.size
            val m = DoubleArray(n)
            m[0] = (vals[1] - vals[0]) / (knots[1] - knots[0]).coerceAtLeast(KNOT_EPSILON)
            m[n - 1] = (vals[n - 1] - vals[n - 2]) / (knots[n - 1] - knots[n - 2]).coerceAtLeast(KNOT_EPSILON)
            for (j in 1 until n - 1) {
                val h0 = (knots[j] - knots[j - 1]).coerceAtLeast(KNOT_EPSILON)
                val h1 = (knots[j + 1] - knots[j]).coerceAtLeast(KNOT_EPSILON)
                val s0 = (vals[j] - vals[j - 1]) / h0
                val s1 = (vals[j + 1] - vals[j]) / h1
                m[j] = (h1 * s0 + h0 * s1) / (h0 + h1)
            }
            for (j in 0 until n) {
                val p = vals[j]
                var lowBound = Double.NEGATIVE_INFINITY
                var highBound = Double.POSITIVE_INFINITY
                if (j > 0) {
                    val hm = (knots[j] - knots[j - 1]).coerceAtLeast(KNOT_EPSILON)
                    lowBound = maxOf(lowBound, 3.0 * (p - hi) / hm)
                    highBound = minOf(highBound, 3.0 * (p - lo) / hm)
                }
                if (j < n - 1) {
                    val hp = (knots[j + 1] - knots[j]).coerceAtLeast(KNOT_EPSILON)
                    lowBound = maxOf(lowBound, 3.0 * (lo - p) / hp)
                    highBound = minOf(highBound, 3.0 * (hi - p) / hp)
                }
                m[j] = m[j].coerceIn(lowBound, highBound)
            }
            return m
        }

        private fun computeMonotoneKnotSlopes(steps: DoubleArray, knots: DoubleArray): DoubleArray {
            val n = steps.size
            val secants = DoubleArray(n - 1) { i ->
                val h = (steps[i + 1] - steps[i]).coerceAtLeast(1.0)
                ((knots[i + 1] - knots[i]) / h).coerceAtLeast(0.0)
            }
            val slopes = DoubleArray(n)
            slopes[0] = secants[0]
            slopes[n - 1] = secants[n - 2]
            for (i in 1 until n - 1) {
                val d0 = secants[i - 1]
                val d1 = secants[i]
                if (d0 <= 0.0 || d1 <= 0.0) {
                    slopes[i] = 0.0
                } else {
                    val h0 = (steps[i] - steps[i - 1]).coerceAtLeast(1.0)
                    val h1 = (steps[i + 1] - steps[i]).coerceAtLeast(1.0)
                    val w1 = 2.0 * h1 + h0
                    val w2 = h1 + 2.0 * h0
                    slopes[i] = (w1 + w2) / (w1 / d0 + w2 / d1)
                }
            }
            for (i in 0 until n - 1) {
                val d = secants[i]
                if (d <= 0.0) {
                    slopes[i] = 0.0
                    slopes[i + 1] = 0.0
                } else {
                    val alpha = slopes[i] / d
                    val beta = slopes[i + 1] / d
                    val radius = hypot(alpha, beta)
                    if (radius > 3.0) {
                        val tau = 3.0 / radius
                        slopes[i] = tau * alpha * d
                        slopes[i + 1] = tau * beta * d
                    }
                }
            }
            return slopes
        }

        private fun evalCubicHermite(
            y0: Double,
            y1: Double,
            m0: Double,
            m1: Double,
            h: Double,
            s: Double,
        ): Double {
            val s2 = s * s
            val s3 = s2 * s
            val h00 = 2.0 * s3 - 3.0 * s2 + 1.0
            val h10 = s3 - 2.0 * s2 + s
            val h01 = -2.0 * s3 + 3.0 * s2
            val h11 = s3 - s2
            return h00 * y0 + h10 * (h * m0) + h01 * y1 + h11 * (h * m1)
        }

        private fun requireStrictOptionalString(obj: JsonObject, field: String): String? {
            val raw = obj.get(field) ?: return null
            if (raw.isNull) return null
            require(raw.isString) { "Field '$field' in .cam.json must be a string" }
            val str = raw.asString()
            require(str.isNotBlank()) { "Field '$field' in .cam.json cannot be blank" }
            return str
        }

        private fun requireStrictLong(obj: JsonObject, field: String): Long {
            val raw = obj.get(field) ?: throw IllegalArgumentException("Missing '$field' in .cam.json")
            require(raw.isNumber) { "Field '$field' in .cam.json must be an integer number" }
            val text = raw.toString().trim()
            val parsedLong = text.toLongOrNull()
            if (parsedLong != null) return parsedLong
            val d = raw.asDouble()
            val l = raw.asLong()
            require(d.isFinite() && d == l.toDouble() && kotlin.math.abs(d) <= 9_007_199_254_740_992.0) {
                "Field '$field' in .cam.json must be an exact integer"
            }
            return l
        }

        private fun requireStrictOptionalLong(obj: JsonObject, field: String): Long? {
            val raw = obj.get(field) ?: return null
            if (raw.isNull) return null
            val l = requireStrictLong(obj, field)
            require(l >= 0L) { "Field '$field' in .cam.json must be a non-negative integer" }
            return l
        }

        private fun requireStrictDouble(obj: JsonObject, field: String): Double {
            val raw = obj.get(field) ?: throw IllegalArgumentException("Missing '$field' in .cam.json")
            require(raw.isNumber) { "Field '$field' in .cam.json must be a number" }
            return raw.asDouble()
        }

        fun decodeJson(raw: String): ReplayDirectorTrack {
            require(raw.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_BYTES) {
                "Sidecar .cam.json exceeds 4 MiB safety limit"
            }
            val parsedRoot = try {
                JsonValue.readJSON(raw)
            } catch (failure: Exception) {
                throw IllegalArgumentException("Malformed .cam.json syntax", failure)
            }
            require(parsedRoot.isObject) { "Root of .cam.json must be a JSON object" }
            val obj = parsedRoot.asObject()
            val verLong = requireStrictLong(obj, "formatVersion")
            require(verLong == CURRENT_FORMAT_VERSION.toLong()) { "Unsupported .cam.json formatVersion: $verLong" }
            val fp = requireStrictOptionalString(obj, "replayFingerprint")
            val mapHash = requireStrictOptionalString(obj, "mapContentHash")
            val lastStep = requireStrictOptionalLong(obj, "replayLastStep")
            val arrVal = obj.get("keyframes") ?: throw IllegalArgumentException("Missing keyframes array")
            require(arrVal.isArray) { "Field 'keyframes' in .cam.json must be an array" }
            val arr = arrVal.asArray()
            require(arr.size() <= MAX_KEYFRAMES) { "Too many director keyframes: ${arr.size()}" }
            val frames = ArrayList<DirectorKeyframe>(arr.size())
            for (item in arr) {
                require(item.isObject) { "Each keyframe in .cam.json must be an object" }
                val ko = item.asObject()
                val step = requireStrictLong(ko, "stepIndex")
                val widVal = ko.get("worldId") ?: throw IllegalArgumentException("Missing worldId")
                require(widVal.isString) { "Field 'worldId' must be a string" }
                val wid = widVal.asString()
                val x = requireStrictDouble(ko, "x")
                val y = requireStrictDouble(ko, "y")
                val zoom = requireStrictDouble(ko, "zoom")
                val modeVal = ko.get("transitionMode")
                val rawMode = if (modeVal == null || modeVal.isNull) {
                    null
                } else {
                    require(modeVal.isString) { "Field 'transitionMode' must be a string" }
                    modeVal.asString()
                }
                val mode = DirectorTransitionMode.fromWire(rawMode)
                frames.add(DirectorKeyframe(step, wid, x, y, zoom, mode))
            }
            return ReplayDirectorTrack(verLong.toInt(), fp, frames, mapHash, lastStep)
        }

        fun loadSidecar(replayFile: Path): ReplayDirectorTrack {
            val camPath = ReplayArchive.existingSidecarCamPath(replayFile) ?: return EMPTY
            val size = Files.size(camPath)
            require(size <= MAX_SIDECAR_BYTES.toLong()) { "Sidecar .cam.json exceeds 4 MiB safety limit" }
            val bytes = Files.readAllBytes(camPath)
            return decodeJson(String(bytes, Charsets.UTF_8))
        }

        /**
         * Pre-validates encoded size `<= 4 MiB` and atomically writes `<base>.cam.json` next to
         * [replayFile] without ever opening or modifying [replayFile] itself.
         */
        fun saveSidecar(replayFile: Path, track: ReplayDirectorTrack): Path {
            check(!ReplayArchiveTransactions.hasUnresolvedRecoveryForReplay(replayFile)) {
                "Replay archive has unresolved transaction recovery; refusing to overwrite or delete sidecar"
            }
            val existingOld = ReplayArchive.existingSidecarCamPath(replayFile)
            val camPath = ReplayArchive.sidecarCamPath(replayFile)
            if (track.isEmpty) {
                Files.deleteIfExists(camPath)
                if (existingOld != null && existingOld != camPath) {
                    Files.deleteIfExists(existingOld)
                }
                return camPath
            }
            val encodedBytes = track.encodeJson().toByteArray(Charsets.UTF_8)
            require(encodedBytes.size in 1..MAX_SIDECAR_BYTES) {
                "Encoded .cam.json exceeds 4 MiB safety limit (${encodedBytes.size} bytes)"
            }
            ReplayArchiveTransactions.publishFileSafely(camPath) { tmp ->
                Files.write(tmp, encodedBytes)
            }
            if (existingOld != null && !runCatching { Files.isSameFile(existingOld, camPath) }.getOrDefault(false)) {
                Files.deleteIfExists(existingOld)
            }
            return camPath
        }
    }
}
