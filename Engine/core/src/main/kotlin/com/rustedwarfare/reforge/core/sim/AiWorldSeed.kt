package com.rustedwarfare.reforge.core.sim

/** Single seed for seat setup and the controller's per-player random stream. */
fun Scenario.aiWorldSeed(): Long = combatContract?.worldSeed?.toLong() ?: fnv1a64(scenarioId)

internal fun fnv1a64(text: String): Long {
    var h = -3750763034362895579L
    for (i in 0 until text.length) {
        h = h xor text[i].code.toLong()
        h *= 1099511628211L
    }
    return h
}
