package com.rustedwarfare.reforge.client.replay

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
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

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
 * Zero-pollution `.cam.json` sidecar director track with Centripetal Catmull-Rom ($\alpha = 0.5$)
 * interpolation over `(x, y, ln(zoom))` and `spline | cut | hold` transitions (`ENG-P041-003` / `ADR-031 §8`).
 * Never modifies or re-signs the companion `.rwrereplay` binary file.
 */
internal class ReplayDirectorTrack(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val replayFingerprint: String? = null,
    keyframes: List<DirectorKeyframe> = emptyList(),
) {
    val keyframes: List<DirectorKeyframe> = keyframes.sortedBy { it.stepIndex }

    init {
        require(formatVersion == CURRENT_FORMAT_VERSION) { "Unsupported .cam.json formatVersion: $formatVersion" }
        require(this.keyframes.size <= MAX_KEYFRAMES) { "Too many director keyframes: ${this.keyframes.size}" }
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
        return ReplayDirectorTrack(formatVersion, replayFingerprint, next)
    }

    fun removeAtStep(stepIndex: Long): ReplayDirectorTrack {
        if (keyframes.none { it.stepIndex == stepIndex }) return this
        return ReplayDirectorTrack(formatVersion, replayFingerprint, keyframes.filterNot { it.stepIndex == stepIndex })
    }

    fun setModeAtStep(stepIndex: Long, mode: DirectorTransitionMode): ReplayDirectorTrack {
        val existing = keyframeAt(stepIndex) ?: return this
        if (existing.transitionMode == mode) return this
        return upsert(existing.copy(transitionMode = mode))
    }

    /**
     * Evaluates the camera pose at [stepPosition]:
     * - `hold`: keeps `k1`'s exact `(worldId, x, y, zoom)` stationary until `k2.stepIndex`;
     * - `cut` or cross-`worldId` boundary (`k1.worldId != k2.worldId`): stays on `k1` prior to
     *   `k2.stepIndex` and hard-cuts immediately upon reaching `k2.stepIndex` (restarting a new
     *   spline segment in the target sub-world);
     * - `spline`: Centripetal Catmull-Rom ($\alpha = 0.5$) over `(x, y, ln(zoom))` across contiguous
     *   same-world spline segments (two-point segments degrade to monotonic smoothstep Hermite).
     */
    fun evaluate(stepPosition: Double): DirectorCameraPose? {
        if (keyframes.isEmpty() || !stepPosition.isFinite()) return null
        val first = keyframes.first()
        if (keyframes.size == 1 || stepPosition <= first.stepIndex.toDouble()) {
            return DirectorCameraPose(first.worldId, first.x, first.y, first.zoom, hardCut = false)
        }
        val last = keyframes.last()
        if (stepPosition >= last.stepIndex.toDouble()) {
            val prev = keyframes[keyframes.lastIndex - 1]
            val cutAtLast = last.transitionMode == DirectorTransitionMode.CUT || prev.worldId != last.worldId
            return DirectorCameraPose(last.worldId, last.x, last.y, last.zoom, hardCut = cutAtLast && stepPosition == last.stepIndex.toDouble())
        }

        // Locate segment [i1, i2] with k1.stepIndex <= stepPosition < k2.stepIndex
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
            return DirectorCameraPose(k1.worldId, k1.x, k1.y, k1.zoom, hardCut = hardCut)
        }

        // HOLD stays locked at k1; CUT / cross-world jumps only when reaching k2 (so stay at k1 before k2)
        if (k1.transitionMode == DirectorTransitionMode.HOLD ||
            k2.transitionMode == DirectorTransitionMode.CUT ||
            k1.worldId != k2.worldId
        ) {
            return DirectorCameraPose(k1.worldId, k1.x, k1.y, k1.zoom, hardCut = false)
        }

        val span = (k2.stepIndex - k1.stepIndex).toDouble().coerceAtLeast(1.0)
        val s = ((stepPosition - k1.stepIndex.toDouble()) / span).coerceIn(0.0, 1.0)

        // Identify contiguous same-world spline neighbors k0 and k3 (do NOT bleed across CUT/HOLD/world boundaries)
        val k0 = if (i1 > 0 && k1.transitionMode == DirectorTransitionMode.SPLINE) {
            val cand = keyframes[i1 - 1]
            if (cand.worldId == k1.worldId && cand.transitionMode != DirectorTransitionMode.HOLD) cand else null
        } else null
        val k3 = if (i2 + 1 < keyframes.size && k2.transitionMode == DirectorTransitionMode.SPLINE) {
            val cand = keyframes[i2 + 1]
            if (cand.worldId == k2.worldId && cand.transitionMode != DirectorTransitionMode.CUT) cand else null
        } else null

        val z1 = ln(k1.zoom)
        val z2 = ln(k2.zoom)

        if (k0 == null && k3 == null) {
            // Isolated two-point spline segment: monotonic C1 smoothstep Hermite (zero overshoot)
            val u = s * s * (3.0 - 2.0 * s)
            val ix = k1.x + (k2.x - k1.x) * u
            val iy = k1.y + (k2.y - k1.y) * u
            val iz = z1 + (z2 - z1) * u
            return DirectorCameraPose(
                worldId = k1.worldId,
                x = ix,
                y = iy,
                zoom = exp(iz).coerceIn(DirectorKeyframe.MIN_ZOOM, DirectorKeyframe.MAX_ZOOM),
                hardCut = false,
            )
        }

        // Centripetal Catmull-Rom (alpha = 0.5) via Barry-Goldman pyramid on (x, y, ln(zoom))
        val p1x = k1.x; val p1y = k1.y; val p1z = z1
        val p2x = k2.x; val p2y = k2.y; val p2z = z2
        val p0x = k0?.x ?: (2.0 * p1x - p2x)
        val p0y = k0?.y ?: (2.0 * p1y - p2y)
        val p0z = k0?.let { ln(it.zoom) } ?: (2.0 * p1z - p2z)
        val p3x = k3?.x ?: (2.0 * p2x - p1x)
        val p3y = k3?.y ?: (2.0 * p2y - p1y)
        val p3z = k3?.let { ln(it.zoom) } ?: (2.0 * p2z - p1z)

        val t0 = 0.0
        val t1 = t0 + centripetalKnotDelta(p0x, p0y, p0z, p1x, p1y, p1z)
        val t2 = t1 + centripetalKnotDelta(p1x, p1y, p1z, p2x, p2y, p2z)
        val t3 = t2 + centripetalKnotDelta(p2x, p2y, p2z, p3x, p3y, p3z)
        val t = t1 + s * (t2 - t1)

        val cx = evalCatmullRom1D(p0x, p1x, p2x, p3x, t0, t1, t2, t3, t)
        val cy = evalCatmullRom1D(p0y, p1y, p2y, p3y, t0, t1, t2, t3, t)
        val cz = evalCatmullRom1D(p0z, p1z, p2z, p3z, t0, t1, t2, t3, t)
        return DirectorCameraPose(
            worldId = k1.worldId,
            x = cx,
            y = cy,
            zoom = exp(cz).coerceIn(DirectorKeyframe.MIN_ZOOM, DirectorKeyframe.MAX_ZOOM),
            hardCut = false,
        )
    }

    fun encodeJson(): String {
        val root = JsonObject().add("formatVersion", formatVersion)
        if (!replayFingerprint.isNullOrBlank()) {
            root.add("replayFingerprint", replayFingerprint)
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
            keyframes == other.keyframes

    override fun hashCode(): Int {
        var r = formatVersion
        r = 31 * r + (replayFingerprint?.hashCode() ?: 0)
        r = 31 * r + keyframes.hashCode()
        return r
    }

    companion object {
        const val CURRENT_FORMAT_VERSION: Int = 1
        const val MAX_KEYFRAMES: Int = 10_000
        private const val CENTRIPETAL_ALPHA: Double = 0.5
        private const val ZOOM_METRIC_WEIGHT: Double = 200.0
        private const val KNOT_EPSILON: Double = 1e-4

        val EMPTY: ReplayDirectorTrack = ReplayDirectorTrack()

        private fun centripetalKnotDelta(
            ax: Double, ay: Double, az: Double,
            bx: Double, by: Double, bz: Double,
        ): Double {
            val dx = bx - ax
            val dy = by - ay
            val dz = (bz - az) * ZOOM_METRIC_WEIGHT
            val dist = sqrt(dx * dx + dy * dy + dz * dz)
            return dist.pow(CENTRIPETAL_ALPHA).coerceAtLeast(KNOT_EPSILON)
        }

        private fun evalCatmullRom1D(
            p0: Double, p1: Double, p2: Double, p3: Double,
            t0: Double, t1: Double, t2: Double, t3: Double,
            t: Double,
        ): Double {
            val a1 = ((t1 - t) / (t1 - t0)) * p0 + ((t - t0) / (t1 - t0)) * p1
            val a2 = ((t2 - t) / (t2 - t1)) * p1 + ((t - t1) / (t2 - t1)) * p2
            val a3 = ((t3 - t) / (t3 - t2)) * p2 + ((t - t2) / (t3 - t2)) * p3
            val b1 = ((t2 - t) / (t2 - t0)) * a1 + ((t - t0) / (t2 - t0)) * a2
            val b2 = ((t3 - t) / (t3 - t1)) * a2 + ((t - t1) / (t3 - t1)) * a3
            return ((t2 - t) / (t2 - t1)) * b1 + ((t - t1) / (t2 - t1)) * b2
        }

        fun decodeJson(raw: String): ReplayDirectorTrack {
            val obj = JsonValue.readJSON(raw).asObject()
            val ver = obj.getInt("formatVersion", -1)
            require(ver == CURRENT_FORMAT_VERSION) { "Unsupported .cam.json formatVersion: $ver" }
            val fp = obj.get("replayFingerprint")?.takeIf { it.isString }?.asString()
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
            return ReplayDirectorTrack(ver, fp, frames)
        }

        fun loadSidecar(replayFile: Path): ReplayDirectorTrack {
            val camPath = ReplayArchive.sidecarCamPath(replayFile)
            if (!Files.isRegularFile(camPath, NOFOLLOW_LINKS)) return EMPTY
            val size = Files.size(camPath)
            require(size <= 4L * 1024 * 1024) { "Sidecar .cam.json exceeds 4 MiB safety limit" }
            val bytes = Files.readAllBytes(camPath)
            return decodeJson(String(bytes, Charsets.UTF_8))
        }

        /**
         * Atomically writes `<base>.cam.json` next to [replayFile] without ever opening or modifying
         * [replayFile] itself. Deleting all keyframes removes the empty sidecar file cleanly.
         */
        fun saveSidecar(replayFile: Path, track: ReplayDirectorTrack): Path {
            val camPath = ReplayArchive.sidecarCamPath(replayFile)
            if (track.isEmpty) {
                Files.deleteIfExists(camPath)
                return camPath
            }
            Files.createDirectories(camPath.parent)
            val tmp = Files.createTempFile(camPath.parent, "cam-pending-", ".tmp")
            try {
                Files.write(tmp, track.encodeJson().toByteArray(Charsets.UTF_8))
                try {
                    Files.move(tmp, camPath, REPLACE_EXISTING, ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, camPath, REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
            return camPath
        }
    }
}
