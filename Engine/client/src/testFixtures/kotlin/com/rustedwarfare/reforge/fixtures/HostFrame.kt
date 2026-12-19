package com.rustedwarfare.reforge.fixtures

import com.rustedwarfare.reforge.client.session.OfflineStepClock
import com.rustedwarfare.reforge.core.sim.Step

fun hostFrame(rate: OfflineStepClock.Rate, firstStep: Long): List<Step> = buildList {
    val clock = OfflineStepClock().apply { setRate(rate) }
    clock.advance(1.0 / 60) { add(simulationTick(firstStep + size)) }
}
