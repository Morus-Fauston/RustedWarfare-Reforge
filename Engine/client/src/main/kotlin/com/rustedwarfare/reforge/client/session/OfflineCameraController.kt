package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.sim.OfflineCameraMotion
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.render.*

/**
 * 3D `(worldId, centerX, centerY, zoom)` scripted camera controller (`ENG-P040-002`):
 * - Smoothstep interpolation over both center coordinates and zoom;
 * - Cross-sub-world switch hook (`onSwitchWorld`) for multi-world camera direction;
 * - Immediate player manual takeover via [takeOver] on pan/zoom/input;
 * - Strict fog-of-war authorization on [OfflineCameraMotion.Follow].
 */
internal class OfflineCameraController(private var map: MapProjection, private val evidence: ClientEvidence = ClientEvidence.NONE) {
    private sealed interface CameraControl {
        val motion: String
        data class Pan(
            val start: Position,
            val destination: Position,
            val startZoom: Double,
            val targetZoom: Double,
            val started: Long,
            val duration: Int,
            val worldId: String?,
        ) : CameraControl {
            override val motion: String get() = "pan"
        }

        data class Follow(
            val unitId: String,
            val worldId: String?,
            val zoom: Double?,
        ) : CameraControl {
            override val motion: String get() = "follow"
        }
    }

    private var active: CameraControl? = null
    private var step = -1L
    val followsUnit: Boolean get() = active is CameraControl.Follow
    val isScriptedControlActive: Boolean get() = active != null

    fun advance(
        stepIndex: Long,
        motions: List<OfflineCameraMotion>,
        authorizedPosition: (String) -> Position?,
    ) = advance(
        stepIndex = stepIndex,
        motions = motions,
        currentWorldId = { "" },
        onSwitchWorld = { false },
        authorizedPosition = authorizedPosition,
    )

    fun advance(
        stepIndex: Long,
        motions: List<OfflineCameraMotion>,
        currentWorldId: () -> String,
        onSwitchWorld: (String) -> Boolean,
        authorizedPosition: (String) -> Position?,
    ) {
        step = stepIndex
        for (motion in motions) {
            stop("replacement")
            when (motion) {
                is OfflineCameraMotion.Locate -> {
                    val targetWid = motion.worldId
                    if (targetWid != null && targetWid != currentWorldId()) {
                        if (!onSwitchWorld(targetWid) && currentWorldId().isNotEmpty()) continue
                    }
                    val z = motion.zoom ?: map.camera.zoom
                    map.setCamera(motion.center, z)
                    record("applied", "locate", null, null)
                }
                is OfflineCameraMotion.Pan -> {
                    val targetWid = motion.worldId
                    if (targetWid != null && targetWid != currentWorldId()) {
                        if (!onSwitchWorld(targetWid) && currentWorldId().isNotEmpty()) continue
                    }
                    val startZoom = map.camera.zoom
                    val targetZoom = (motion.zoom ?: startZoom).coerceIn(map.minZoom, map.maxZoom)
                    active = CameraControl.Pan(
                        start = map.camera.center,
                        destination = motion.center,
                        startZoom = startZoom,
                        targetZoom = targetZoom,
                        started = step,
                        duration = motion.durationTicks.coerceAtLeast(1),
                        worldId = targetWid,
                    )
                    record("started", "pan", null, null)
                }
                is OfflineCameraMotion.Follow -> {
                    val targetWid = motion.worldId
                    if (targetWid != null && targetWid != currentWorldId()) {
                        if (!onSwitchWorld(targetWid) && currentWorldId().isNotEmpty()) continue
                    }
                    val point = authorizedPosition(motion.unitId)
                    if (point == null) {
                        record("ended", "follow", "target-unavailable", null)
                    } else {
                        active = CameraControl.Follow(motion.unitId, targetWid, motion.zoom)
                        map.setCamera(point, motion.zoom ?: map.camera.zoom)
                        record("started", "follow", null, motion.unitId)
                    }
                }
                OfflineCameraMotion.TargetUnavailable -> record("ended", "follow", "target-unavailable", null)
            }
        }
        when (val control = active) {
            is CameraControl.Pan -> {
                if (control.worldId != null && control.worldId != currentWorldId()) {
                    stop("world-switched")
                    return
                }
                val time = ((step - control.started).toDouble() / control.duration).coerceIn(0.0, 1.0)
                val weight = time * time * (3.0 - 2.0 * time)
                val nextPos = Position(
                    control.start.x + (control.destination.x - control.start.x) * weight,
                    control.start.y + (control.destination.y - control.start.y) * weight,
                )
                val nextZoom = control.startZoom + (control.targetZoom - control.startZoom) * weight
                map.setCamera(nextPos, nextZoom)
                if (time == 1.0) stop("completed") else if (step % 15 == 0L) record("sample", control.motion, null, null)
            }
            is CameraControl.Follow -> {
                if (control.worldId != null && control.worldId != currentWorldId()) {
                    stop("world-switched")
                    return
                }
                val point = authorizedPosition(control.unitId)
                if (point == null) stop("target-unavailable") else {
                    map.setCamera(point, control.zoom ?: map.camera.zoom)
                    if (step % 15 == 0L) record("sample", control.motion, null, control.unitId)
                }
            }
            null -> Unit
        }
    }

    fun takeOver(reason: String) = stop(reason)

    fun rebind(projection: MapProjection) {
        map = projection
    }

    private fun stop(reason: String) {
        val control = active ?: return
        active = null
        record("ended", control.motion, reason, null)
    }

    private fun record(phase: String, motion: String, reason: String?, target: String?) =
        evidence.record("camera-script") {
            mapOf("phase" to phase, "motion" to motion, "reason" to reason, "targetUnitId" to target,
                "stepIndex" to step, "center" to map.camera.center.fields(), "zoom" to map.camera.zoom)
        }
}
