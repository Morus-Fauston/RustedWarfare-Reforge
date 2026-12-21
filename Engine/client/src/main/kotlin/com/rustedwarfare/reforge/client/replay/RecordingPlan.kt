package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.outgame.SkirmishLaunchConfig
import com.rustedwarfare.reforge.client.save.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.*

class RecordingPlan internal constructor(
    private val identity: ReplayIdentity,
    private val launch: SkirmishLaunchConfig?,
    private val interval: Int = ReplayRecorder.DEFAULT_INTERVAL,
) {
    internal fun start(host: OfflineSandboxHost): ReplayRecorder {
        val config = launch ?: return ReplayRecorder(host, identity, interval)
        val portable = config.copy(mapId = identity.mapId, seats = config.seats.map { it.copy(customName = null) })
        return ReplayRecorder(host, identity, interval, config.randomSeed, config.saveMode) { writeLaunch(portable) }
    }
}
