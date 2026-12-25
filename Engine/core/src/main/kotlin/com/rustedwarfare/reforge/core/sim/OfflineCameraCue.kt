package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

sealed interface OfflineCameraMotion {
    data class Locate(
        val center: Position,
        val worldId: String? = null,
        val zoom: Double? = null,
    ) : OfflineCameraMotion

    data class Pan(
        val center: Position,
        val durationTicks: Int,
        val worldId: String? = null,
        val zoom: Double? = null,
    ) : OfflineCameraMotion

    data class Follow(
        val unitId: String,
        val worldId: String? = null,
        val zoom: Double? = null,
    ) : OfflineCameraMotion

    data object TargetUnavailable : OfflineCameraMotion
}

data class OfflineCameraCue(val stepIndex: Long, val playerId: String, val motion: OfflineCameraMotion)
