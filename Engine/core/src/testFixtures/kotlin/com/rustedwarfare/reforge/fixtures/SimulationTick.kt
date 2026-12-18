package com.rustedwarfare.reforge.fixtures

import com.rustedwarfare.reforge.core.sim.Step

fun simulationTick(index: Long) = Step(index, 1.0, "sim-tick")
