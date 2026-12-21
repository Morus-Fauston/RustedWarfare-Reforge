package com.rustedwarfare.reforge.client

import kotlin.test.*

class SeaBenchmarkTest {
    @Test fun fixedSpectatorConfigurationAndMeasurement() {
        val spec = SeaBenchmark()
        val launch = spec.config(null)
        assertEquals("cross-sea-3v3", launch.catalogSceneId)
        assertTrue(launch.spectatorMode)
        assertEquals(List(6) { it % 2 }, launch.seats.map { it.teamIndex })
        assertEquals(12345L, launch.randomSeed)
        assertFalse(spec.observe(599, 1))
        assertFalse(spec.observe(600, 2))
        assertFalse(spec.observe(5999, 11_000_000_002L))
        assertTrue(spec.observe(6005, 11_250_000_002L))
        assertEquals(5405.0 / 675, spec.rate, .00001)
        assertTrue(spec.environment(null).contains("\"elapsedNs\":11250000000"))
        assertTrue(spec.environment(null).contains("\"startStep\":600"))
        assertFails { SeaBenchmark(target = 0) }
        assertFails { SeaBenchmark(original = true).config(null) }
    }
}
