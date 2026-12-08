package com.rustedwarfare.reforge.client

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Public storefront & single-source version synchronization guard (`UI-P008-007` / `D-127 §3.7`):
 * - Root `LICENSE` (Apache-2.0 Sections 1-9, no unfilled `[yyyy]` appendix placeholder) & `NOTICE` (`Copyright 2026 Fauston Morus`);
 * - `Engine/build.gradle.kts` line 12 single-source version extraction matching [ReforgeVersion.DISPLAY_VERSION];
 * - Root `README.md` header version & license scope alignment;
 * - Root `AGENTS.md` public-clone private directory notice with preserved internal workflow links;
 * - GLES 2.0 fog shader source portability guard.
 */
class UiP008007StorefrontAndVersionSyncGuardTest {

    private fun findRepoRoot(): Path {
        var dir = Path.of("").toAbsolutePath().normalize()
        repeat(6) {
            if (Files.isDirectory(dir.resolve("Engine/client/src/main/kotlin"))) return dir
            dir = dir.parent ?: return@repeat
        }
        error("Could not locate repository root from ${Path.of("").toAbsolutePath()}")
    }

    @Test
    fun `root LICENSE and NOTICE match Apache-2_0 and personal copyright contract`() {
        val root = findRepoRoot()
        val licenseFile = root.resolve("LICENSE")
        val noticeFile = root.resolve("NOTICE")
        assertTrue(Files.isRegularFile(licenseFile), "Missing root LICENSE file")
        assertTrue(Files.isRegularFile(noticeFile), "Missing root NOTICE file")

        val licenseText = Files.readString(licenseFile, StandardCharsets.UTF_8)
        assertTrue("Apache License" in licenseText, "LICENSE must declare Apache License")
        assertTrue("Version 2.0, January 2004" in licenseText, "LICENSE must declare Version 2.0, January 2004")
        assertTrue("END OF TERMS AND CONDITIONS" in licenseText, "LICENSE must include full Sections 1-9")
        assertFalse("[yyyy]" in licenseText, "LICENSE must not retain unfilled [yyyy] placeholder")
        assertFalse("[name of copyright owner]" in licenseText, "LICENSE must not retain unfilled copyright placeholder")

        val noticeText = Files.readString(noticeFile, StandardCharsets.UTF_8)
        assertTrue("Copyright 2026 Fauston Morus" in noticeText, "NOTICE must declare personal Copyright 2026 Fauston Morus")
        assertTrue("Apache License, Version 2.0" in noticeText, "NOTICE must reference Apache License, Version 2.0")
        assertTrue("not\naffiliated" in noticeText || "not affiliated" in noticeText, "NOTICE must include non-affiliation notice")
    }

    @Test
    fun `gradle build version, README header, and ReforgeVersion stay strictly synchronized`() {
        val root = findRepoRoot()
        val expectedDisplayVersion = ReforgeVersion.DISPLAY_VERSION
        val expectedGradleVersion = expectedDisplayVersion.removePrefix("v")
        assertTrue(
            Regex("""^v\d+\.\d+\.\d+$""").matches(expectedDisplayVersion),
            "ReforgeVersion.DISPLAY_VERSION must match vX.Y.Z, got '$expectedDisplayVersion'",
        )

        val engineBuildFile = root.resolve("Engine/build.gradle.kts")
        assertTrue(Files.isRegularFile(engineBuildFile), "Missing Engine/build.gradle.kts")
        val buildLines = Files.readAllLines(engineBuildFile, StandardCharsets.UTF_8)
        assertTrue(buildLines.size >= 12, "Engine/build.gradle.kts unexpectedly short")
        val line12 = buildLines[11].trim()
        assertFalse("0.1.0-SNAPSHOT" in line12, "Engine/build.gradle.kts line 12 must not hardcode 0.1.0-SNAPSHOT")
        assertTrue(line12.startsWith("version = "), "Engine/build.gradle.kts line 12 must define version = ...")
        assertTrue("ReforgeVersion.kt" in line12, "Engine/build.gradle.kts line 12 must read ReforgeVersion.kt")

        val versionSource = Files.readString(
            root.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt"),
            StandardCharsets.UTF_8,
        )
        val parsedGradleVersion = Regex("""DISPLAY_VERSION\s*:\s*String\s*=\s*"v?([^"]+)"""")
            .find(versionSource)
            ?.groupValues
            ?.get(1)
        assertEquals(
            expectedGradleVersion,
            parsedGradleVersion,
            "Engine/build.gradle.kts regex extraction must match ReforgeVersion.DISPLAY_VERSION without leading 'v'",
        )

        val readmeText = Files.readString(root.resolve("README.md"), StandardCharsets.UTF_8)
        val readmeHeaderVersion = Regex("""\(`(v\d+\.\d+\.\d+)`\s*·\s*`1\.0 RC`""").find(readmeText)?.groupValues?.get(1)
        assertNotNull(readmeHeaderVersion, "README.md header must declare version label (`vX.Y.Z` · `1.0 RC`)")
        assertEquals(
            expectedDisplayVersion,
            readmeHeaderVersion,
            "README.md header version ($readmeHeaderVersion) drifted from ReforgeVersion.DISPLAY_VERSION ($expectedDisplayVersion)",
        )
        assertTrue("Apache-2.0" in readmeText && "LICENSE" in readmeText && "NOTICE" in readmeText)
        assertTrue("THIRD_PARTY_AUDIO.md" in readmeText)
        assertTrue("excluded from this repository's Apache-2.0 license" in readmeText)
    }

    @Test
    fun `root AGENTS_md documents private directory boundaries while preserving internal workflow links`() {
        val root = findRepoRoot()
        val agentsText = Files.readString(root.resolve("AGENTS.md"), StandardCharsets.UTF_8)
        val topHeaderWindow = agentsText.lines().take(12).joinToString("\n")
        assertTrue("Docs/" in topHeaderWindow, "AGENTS.md top notice must mention Docs/")
        assertTrue(".scratch/" in topHeaderWindow, "AGENTS.md top notice must mention .scratch/")
        assertTrue("TestLab/" in topHeaderWindow, "AGENTS.md top notice must mention TestLab/")
        assertTrue(".gitignore" in topHeaderWindow, "AGENTS.md top notice must explain .gitignore exclusion")
        assertTrue("[Docs 总入口](Docs/README.md)" in agentsText, "AGENTS.md must keep Docs/README.md link intact")
        assertTrue("[执行导航](.scratch/开发票据/执行导航.md)" in agentsText, "AGENTS.md must keep execution nav link intact")
    }

    @Test
    fun `fog shader sources comply with GLES 2_0 portability rules`() {
        val shaders = listOf(
            "DYNAMIC_MIST_FRAGMENT_SHADER" to FogEffectShader.DYNAMIC_MIST_FRAGMENT_SHADER,
            "FOG_GHOST_FRAGMENT_SHADER" to FogEffectShader.FOG_GHOST_FRAGMENT_SHADER,
        )
        for ((name, source) in shaders) {
            assertTrue("#ifdef GL_ES" in source, "$name must guard precision with #ifdef GL_ES")
            assertTrue("precision mediump float;" in source, "$name must declare mediump float precision for GLES 2.0")
            assertFalse("#version 3" in source, "$name must stay GLES 2.0 compatible (no #version 3xx)")
            assertFalse("texelFetch" in source, "$name must not use desktop/GLES3 texelFetch")
        }
    }
}
