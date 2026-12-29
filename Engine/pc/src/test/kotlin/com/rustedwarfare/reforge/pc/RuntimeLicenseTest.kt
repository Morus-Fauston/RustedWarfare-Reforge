package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.assets.ThirdPartyLicenseCatalog
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class RuntimeLicenseTest {
    @Test fun packagedLicensesMatchBothResolvedRuntimeGraphsInBothDirections() {
        val rows = checkNotNull(System.getProperty("reforge.runtimeSnapshot")).split(java.io.File.pathSeparator)
            .flatMap { Files.readAllLines(Path.of(it)) }
        for (scope in listOf("pc:runtimeClasspath", "android:releaseRuntimeClasspath", "android:debugRuntimeClasspath")) {
            assertTrue(rows.any { it.startsWith("$scope ") })
        }
        val actual = rows.map { it.substringAfter(' ') }.toSet()
        val catalog = ThirdPartyLicenseCatalog.load()
        catalog.checkRuntime(actual)
        assertFailsWith<IllegalArgumentException> { catalog.checkRuntime(actual + "sample:extra:1") }
        assertFailsWith<IllegalArgumentException> { catalog.checkRuntime(actual - actual.first()) }
        assertEquals(setOf("Noto Sans SC", "JetBrains Mono"),
            catalog.entries.filter { it.spdx == "OFL-1.1" }.map { it.name }.toSet())
        for (item in catalog.entries) {
            assertTrue(catalog.text(item).length > 250)
        }
    }
}
