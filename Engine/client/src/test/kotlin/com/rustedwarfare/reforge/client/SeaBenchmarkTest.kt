package com.rustedwarfare.reforge.client

import kotlin.test.*

class SeaBenchmarkTest {
    @Test fun environmentIsBoundedAndPrivatePerHost() {
        val phone = BootstrapScreen.Environment("Android\r15", "A..B|/?!", "/home/private/chip")
        assertEquals("Android 15", phone.osVersion)
        assertFalse(phone.socModel.contains("private"))
        val name = phone.bundleName(java.time.LocalDateTime.of(2026, 12, 22, 14, 22, 28))
        assertTrue(name.endsWith(" 2026.12.22 14.22.28.zip"))
        assertTrue(BootstrapScreen.Environment.isBundleName(name))
        assertFalse(".." in name)
        assertFalse(BootstrapScreen.Environment.isBundleName("0.10.12 A..B 2026.12.22 14.22.28.zip"))
        assertFalse(BootstrapScreen.Environment.isBundleName("0.10.12 A  B 2026.12.22 14.22.28.zip"))
        assertFalse(BootstrapScreen.Environment.isBundleName("0.10.12 A 2026.02.30 00.00.00.zip"))
        val desktop = desktopEnvironment()
        assertEquals("Desktop PC", desktop.deviceModel)
        assertTrue(desktop.osVersion.contains(System.getProperty("os.arch")))
        assertTrue(desktop.socModel.isNotBlank())
        assertFalse(desktop.socModel.contains(System.getProperty("user.home")))
        val long = BootstrapScreen.Environment("x".repeat(200), "y".repeat(200), "z".repeat(200))
        assertTrue(long.osVersion.length <= 96 && long.socModel.length <= 96 && long.deviceModel.length <= 96)
        assertTrue(BootstrapScreen.Environment.isBundleName(long.bundleName()))
        assertEquals("Android 15", phone.osVersion)
    }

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
