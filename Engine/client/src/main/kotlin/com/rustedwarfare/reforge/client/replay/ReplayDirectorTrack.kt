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
        fun fromWire(raw: String?): DirectorTransitionMode = when (raw?.trim()?.lowercase()) {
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
 * Catmull-Rom ($\alpha = 0.5$) interpolation over `(x, y, ln(zoom))` and `spline | cut | hold`
 * transitions. Never modifies or re-signs the companion `.rwrereplay` binary file.
 */
internal class ReplayDirectorTrack(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val replayFingerprint: String? = null,
    keyframes: List<DirectorKeyframe> = emptyList(),
    val mapContentHash: String? = null,
    val replayLastStep: Long? = null,
) {
    val keyframes: List<DirectorKeyframe> = keyframes.sortedBy { it.stepIndex }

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

    fun withReplayBinding(header: ReplayHeader): ReplayDirectorTrack = ReplayDirectorTrack(
        formatVersion = formatVersion,
        replayFingerprint = pairingFingerprint(header),
        keyframes = keyframes,
        mapContentHash = header.terrainHash,
        replayLastStep = header.lastStep,
    )

    fun validateAgainstReplay(
        replayFile: Path,
        header: ReplayHeader? = null,
        knownWorldIds: Set<String>? = null,
    ) {
        val resolvedHeader = header ?: ReplayTape.scanHeader(replayFile)
        if (!mapContentHash.isNullOrBlank()) {
            require(mapContentHash == resolvedHeader.terrainHash) {
                "Director sidecar mapContentHash mismatch"
            }
        }
        if (replayLastStep != null) {
            require(replayLastStep == resolvedHeader.lastStep) {
                "Director sidecar replayLastStep ($replayLastStep) mismatches replay (${resolvedHeader.lastStep})"
            }
        }
        if (!replayFingerprint.isNullOrBlank()) {
            require(replayFingerprint == pairingFingerprint(resolvedHeader)) {
                "Director sidecar replayFingerprint does not match target replay"
            }
        }
        for (kf in keyframes) {
            require(kf.stepIndex in 0L..resolvedHeader.lastStep) {
                "Director keyframe step ${kf.stepIndex} exceeds replay lastStep ${resolvedHeader.lastStep}"
            }
        }
        val validWorlds = knownWorldIds ?: ReplayArchive.load(replayFile).inspectWorldIds()
        for (kf in keyframes) {
            require(kf.worldId in validWorlds) {
                "Director keyframe references unknown worldId '${kf.worldId}' (valid: $validWorlds)"
            }
        }
    }

    /**
     * Evaluates the camera pose at [stepPosition]:
     * - `hold`: keeps `k1`'s bounded `(worldId, x, y, zoom)` stationary until `k2.stepIndex`;
     * - `cut` or cross-`worldId` boundary (`k1.worldId != k2.worldId`): stays on `k1` prior to
     *   `k2.stepIndex` and hard-cuts immediately upon reaching `k2.stepIndex`;
     * - `spline`: Centripetal Catmull-Rom ($\alpha = 0.5$) over `(x, y, ln(zoom))` reparameterized
     *   by a monotone $C^1$ step-to-knot mapping $T(\text{step})$ across the entire contiguous
     *   same-world spline chain so $(dx/d\text{step}, dy/d\text{step}, d\ln(\text{zoom})/d\text{step})$
     *   are strictly continuous across unequal distances and unequal step durations.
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

        var i1 = 0
        for (i in 0 until keyframes.lastIndex) {
            if (stepPosition >= keyframes[i].stepIndex.toDouble() && stepPosition < keyframes[i + 1].stepIndex.toDouble()) {
                i1 = i
                break
            }
        }
        val i2 = i1 + 1
        val k1 = keyframes[i1]
        val k2 = keyframes[i2]

        if (stepPosition == k1.stepIndex.toDouble()) {
            val hardCut = i1 > 0 && (k1.transitionMode == DirectorTransitionMode.CUT || keyframes[i1 - 1].worldId != k1.worldId)
            return safePose(k1.worldId, k1.x, k1.y, k1.zoom, hardCut = hardCut)
        }

        if (k1.transitionMode == DirectorTransitionMode.HOLD ||
            k2.transitionMode == DirectorTransitionMode.CUT ||
            k1.worldId != k2.worldId
        ) {
            return safePose(k1.worldId, k1.x, k1.y, k1.zoom, hardCut = false)
        }

        // Expand maximal contiguous same-world spline sub-chain [chainStart..chainEnd] containing [i1, i2]
        var chainStart = i1
        while (chainStart > 0 && keyframes[chainStart].transitionMode == DirectorTransitionMode.SPLINE) {
            val prev = keyframes[chainStart - 1]
            if (prev.worldId == k1.worldId && prev.transitionMode != DirectorTransitionMode.HOLD) {
                chainStart--
            } else {
                break
            }
        }
        var chainEnd = i2
        while (chainEnd < keyframes.lastIndex && keyframes[chainEnd].transitionMode == DirectorTransitionMode.SPLINE) {
            val next = keyframes[chainEnd + 1]
            if (next.worldId == k2.worldId && next.transitionMode != DirectorTransitionMode.CUT) {
                chainEnd++
            } else {
                break
            }
        }

        val span = (k2.stepIndex - k1.stepIndex).toDouble().coerceAtLeast(1.0)
        val s = ((stepPosition - k1.stepIndex.toDouble()) / span).coerceIn(0.0, 1.0)

        if (chainEnd - chainStart == 1) {
            val x1 = safeCoord(k1.x); val y1 = safeCoord(k1.y); val z1 = ln(k1.zoom)
            val x2 = safeCoord(k2.x); val y2 = safeCoord(k2.y); val z2 = ln(k2.zoom)
            val u = s * s * (3.0 - 2.0 * s)
            val ix = (1.0 - u) * x1 + u * x2
            val iy = (1.0 - u) * y1 + u * y2
            val iz = (1.0 - u) * z1 + u * z2
            return safePose(k1.worldId, ix, iy, exp(iz), hardCut = false)
        }

        val chainLen = chainEnd - chainStart + 1
        val steps = DoubleArray(chainLen)
        val xs = DoubleArray(chainLen)
        val ys = DoubleArray(chainLen)
        val zs = DoubleArray(chainLen)
        for (j in 0 until chainLen) {
            val kf = keyframes[chainStart + j]
            steps[j] = kf.stepIndex.toDouble()
            xs[j] = safeCoord(kf.x)
            ys[j] = safeCoord(kf.y)
            zs[j] = ln(kf.zoom)
        }
        val knots = DoubleArray(chainLen)
        for (j in 0 until chainLen - 1) {
            knots[j + 1] = knots[j] + centripetalKnotDelta(xs[j], ys[j], zs[j], xs[j + 1], ys[j + 1], zs[j + 1])
        }
        val knotSlopes = computeMonotoneKnotSlopes(steps, knots)
        val localIdx = i1 - chainStart
        val t = evalCubicHermite(
            y0 = knots[localIdx],
            y1 = knots[localIdx + 1],
            m0 = knotSlopes[localIdx],
            m1 = knotSlopes[localIdx + 1],
            h = span,
            s = s,
        ).coerceIn(knots[localIdx], knots[localIdx + 1])

        val p1x = xs[localIdx]; val p1y = ys[localIdx]; val p1z = zs[localIdx]
        val p2x = xs[localIdx + 1]; val p2y = ys[localIdx + 1]; val p2z = zs[localIdx + 1]
        val t1 = knots[localIdx]
        val t2 = knots[localIdx + 1]

        val p0x: Double; val p0y: Double; val p0z: Double; val t0: Double
        if (localIdx > 0) {
            p0x = xs[localIdx - 1]; p0y = ys[localIdx - 1]; p0z = zs[localIdx - 1]
            t0 = knots[localIdx - 1]
        } else {
            p0x = safeCoord(2.0 * p1x - p2x)
            p0y = safeCoord(2.0 * p1y - p2y)
            p0z = (2.0 * p1z - p2z).coerceIn(MIN_LOG_ZOOM * 2.0, MAX_LOG_ZOOM * 2.0)
            t0 = t1 - centripetalKnotDelta(p0x, p0y, p0z, p1x, p1y, p1z)
        }

        val p3x: Double; val p3y: Double; val p3z: Double; val t3: Double
        if (localIdx + 2 < chainLen) {
            p3x = xs[localIdx + 2]; p3y = ys[localIdx + 2]; p3z = zs[localIdx + 2]
            t3 = knots[localIdx + 2]
        } else {
            p3x = safeCoord(2.0 * p2x - p1x)
            p3y = safeCoord(2.0 * p2y - p1y)
            p3z = (2.0 * p2z - p1z).coerceIn(MIN_LOG_ZOOM * 2.0, MAX_LOG_ZOOM * 2.0)
            t3 = t2 + centripetalKnotDelta(p2x, p2y, p2z, p3x, p3y, p3z)
        }

        val cx = evalCatmullRom1D(p0x, p1x, p2x, p3x, t0, t1, t2, t3, t)
        val cy = evalCatmullRom1D(p0y, p1y, p2y, p3y, t0, t1, t2, t3, t)
        val cz = evalCatmullRom1D(p0z, p1z, p2z, p3z, t0, t1, t2, t3, t)
            .coerceIn(MIN_LOG_ZOOM, MAX_LOG_ZOOM)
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

        val EMPTY: ReplayDirectorTrack = ReplayDirectorTrack()

        fun pairingFingerprint(header: ReplayHeader): String {
            val raw = "RWRE-CAM-PAIR-V1|${header.identity.mapId}|${header.terrainHash}|${header.seed}|${header.lastStep}"
            return MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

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
            // Fritsch-Carlson strict monotonicity circle limit (alpha^2 + beta^2 <= 9)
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

        private fun evalCatmullRom1D(
            p0: Double, p1: Double, p2: Double, p3: Double,
            t0: Double, t1: Double, t2: Double, t3: Double,
            t: Double,
        ): Double {
            val u01 = (t - t0) / (t1 - t0)
            val u12 = (t - t1) / (t2 - t1)
            val u23 = (t - t2) / (t3 - t2)
            val a1 = (1.0 - u01) * p0 + u01 * p1
            val a2 = (1.0 - u12) * p1 + u12 * p2
            val a3 = (1.0 - u23) * p2 + u23 * p3
            val v02 = (t - t0) / (t2 - t0)
            val v13 = (t - t1) / (t3 - t1)
            val b1 = (1.0 - v02) * a1 + v02 * a2
            val b2 = (1.0 - v13) * a2 + v13 * a3
            return (1.0 - u12) * b1 + u12 * b2
        }

        fun decodeJson(raw: String): ReplayDirectorTrack {
            require(raw.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_BYTES) {
                "Sidecar .cam.json exceeds 4 MiB safety limit"
            }
            val obj = JsonValue.readJSON(raw).asObject()
            val ver = obj.getInt("formatVersion", -1)
            require(ver == CURRENT_FORMAT_VERSION) { "Unsupported .cam.json formatVersion: $ver" }
            val fp = obj.get("replayFingerprint")?.takeIf { it.isString }?.asString()
            val mapHash = obj.get("mapContentHash")?.takeIf { it.isString }?.asString()
            val lastStep = obj.get("replayLastStep")?.takeIf { it.isNumber }?.asLong()
            val arrVal = obj.get("keyframes") ?: throw IllegalArgumentException("Missing keyframes array")
            val arr = arrVal.asArray()
            require(arr.size() <= MAX_KEYFRAMES) { "Too many director keyframes: ${arr.size()}" }
            val frames = ArrayList<DirectorKeyframe>(arr.size())
            for (item in arr) {
                val ko = item.asObject()
                val step = ko.get("stepIndex")?.asLong() ?: throw IllegalArgumentException("Missing stepIndex")
                val wid = ko.get("worldId")?.asString() ?: throw IllegalArgumentException("Missing worldId")
                val x = ko.get("x")?.asDouble() ?: throw IllegalArgumentException("Missing x")
                val y = ko.get("y")?.asDouble() ?: throw IllegalArgumentException("Missing y")
                val zoom = ko.get("zoom")?.asDouble() ?: throw IllegalArgumentException("Missing zoom")
                val mode = DirectorTransitionMode.fromWire(ko.get("transitionMode")?.takeIf { it.isString }?.asString())
                frames.add(DirectorKeyframe(step, wid, x, y, zoom, mode))
            }
            return ReplayDirectorTrack(ver, fp, frames, mapHash, lastStep)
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
            Files.createDirectories(camPath.parent)
            val tmp = Files.createTempFile(camPath.parent, "cam-pending-", ".tmp")
            try {
                Files.write(tmp, encodedBytes)
                try {
                    Files.move(tmp, camPath, REPLACE_EXISTING, ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, camPath, REPLACE_EXISTING)
                }
                if (existingOld != null && !runCatching { Files.isSameFile(existingOld, camPath) }.getOrDefault(false)) {
                    Files.deleteIfExists(existingOld)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
            return camPath
        }
    }
}
