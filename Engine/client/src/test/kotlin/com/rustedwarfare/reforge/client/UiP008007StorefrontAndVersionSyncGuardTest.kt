package com.rustedwarfare.reforge.client

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.render.*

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

    private fun readNormalizedUtf8(file: Path): String =
        normalizeLineEndings(Files.readString(file, StandardCharsets.UTF_8))

    private fun normalizeLineEndings(raw: String): String =
        raw.replace("\r\n", "\n").replace('\r', '\n')

    private fun assertValidNoticeContent(rawNoticeText: String) {
        val noticeText = normalizeLineEndings(rawNoticeText)
        assertTrue("Copyright 2026 Fauston Morus" in noticeText, "NOTICE must declare personal Copyright 2026 Fauston Morus")
        assertTrue("Apache License, Version 2.0" in noticeText, "NOTICE must reference Apache License, Version 2.0")
        assertTrue("not\naffiliated" in noticeText || "not affiliated" in noticeText, "NOTICE must include non-affiliation notice")
    }

    @Test
    fun `root gitattributes, LICENSE, and NOTICE match cross-platform line-ending and Apache-2_0 contract`() {
        val root = findRepoRoot()
        val gitattributesFile = root.resolve(".gitattributes")
        val licenseFile = root.resolve("LICENSE")
        val noticeFile = root.resolve("NOTICE")
        assertTrue(Files.isRegularFile(gitattributesFile), "Missing root .gitattributes file")
        assertTrue(Files.isRegularFile(licenseFile), "Missing root LICENSE file")
        assertTrue(Files.isRegularFile(noticeFile), "Missing root NOTICE file")

        val gitattributesText = readNormalizedUtf8(gitattributesFile)
        assertTrue("* text=auto eol=lf" in gitattributesText, ".gitattributes must default text files to LF")
        assertTrue("*.bat text eol=crlf" in gitattributesText, ".gitattributes must preserve CRLF for .bat")
        assertTrue("*.cmd text eol=crlf" in gitattributesText, ".gitattributes must preserve CRLF for .cmd")
        assertTrue("*.png binary" in gitattributesText && "*.wav binary" in gitattributesText, ".gitattributes must mark binary assets")

        val licenseText = readNormalizedUtf8(licenseFile)
        assertTrue("Apache License" in licenseText, "LICENSE must declare Apache License")
        assertTrue("Version 2.0, January 2004" in licenseText, "LICENSE must declare Version 2.0, January 2004")
        assertTrue("END OF TERMS AND CONDITIONS" in licenseText, "LICENSE must include full Sections 1-9")
        assertFalse("[yyyy]" in licenseText, "LICENSE must not retain unfilled [yyyy] placeholder")
        assertFalse("[name of copyright owner]" in licenseText, "LICENSE must not retain unfilled copyright placeholder")

        val rawNotice = Files.readString(noticeFile, StandardCharsets.UTF_8)
        assertValidNoticeContent(rawNotice)
        // Explicitly verify Windows core.autocrlf=true (\r\n) checkout compatibility
        val simulatedCrlfNotice = normalizeLineEndings(rawNotice).replace("\n", "\r\n")
        assertTrue("\r\n" in simulatedCrlfNotice)
        assertValidNoticeContent(simulatedCrlfNotice)
    }

    @Test
    fun `gradle build version, README header, CITATION_cff, and ReforgeVersion stay strictly synchronized`() {
        val root = findRepoRoot()
        val expectedDisplayVersion = ReforgeVersion.DISPLAY_VERSION
        val research = root.resolve("Engine/research/src/main/kotlin/com/rustedwarfare/reforge/research/ResearchStateHash.kt")
        val researchVersion = Regex("""RESEARCH_ENGINE_VERSION\s*:\s*String\s*=\s*"([^"]+)"""")
            .find(readNormalizedUtf8(research))?.groupValues?.get(1)
        assertEquals(expectedDisplayVersion, researchVersion, "Tournament results must identify the same engine build")
        val expectedGradleVersion = expectedDisplayVersion.removePrefix("v")
        assertTrue(
            Regex("""^v0\.12\.(0|[1-9]\d*)$""").matches(expectedDisplayVersion),
            "ReforgeVersion.DISPLAY_VERSION must stay in the authorized v0.12.x development series, got '$expectedDisplayVersion'",
        )

        val engineBuildFile = root.resolve("Engine/build.gradle.kts")
        assertTrue(Files.isRegularFile(engineBuildFile), "Missing Engine/build.gradle.kts")
        val buildLines = readNormalizedUtf8(engineBuildFile).lines()
        assertTrue(buildLines.size >= 12, "Engine/build.gradle.kts unexpectedly short")
        val line12 = buildLines[11].trim()
        assertFalse("0.1.0-SNAPSHOT" in line12, "Engine/build.gradle.kts line 12 must not hardcode 0.1.0-SNAPSHOT")
        assertTrue(line12.startsWith("version = "), "Engine/build.gradle.kts line 12 must define version = ...")
        assertTrue("ReforgeVersion.kt" in line12, "Engine/build.gradle.kts line 12 must read ReforgeVersion.kt")

        val versionSource = readNormalizedUtf8(
            root.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/ReforgeVersion.kt"),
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

        val readmeText = readNormalizedUtf8(root.resolve("README.md"))
        val readmeHeaderVersion = Regex("""\(`(v\d+\.\d+\.\d+)`\s*·\s*`1\.0 RC`""").find(readmeText)?.groupValues?.get(1)
        assertNotNull(readmeHeaderVersion, "README.md header must declare version label (`vX.Y.Z` · `1.0 RC`)")
        assertEquals(
            expectedDisplayVersion,
            readmeHeaderVersion,
            "README.md header version ($readmeHeaderVersion) drifted from ReforgeVersion.DISPLAY_VERSION ($expectedDisplayVersion)",
        )
        val readmeBibtexVersion = Regex("""version\s*=\s*\{([^}]+)\}""").find(readmeText)?.groupValues?.get(1)?.trim()
        assertEquals(
            expectedGradleVersion,
            readmeBibtexVersion,
            "README.md BibTeX version ($readmeBibtexVersion) drifted from ReforgeVersion ($expectedGradleVersion)",
        )
        assertTrue("Apache-2.0" in readmeText && "LICENSE" in readmeText && "NOTICE" in readmeText)
        assertTrue("THIRD_PARTY_AUDIO.md" in readmeText)
        assertTrue("excluded from this repository's Apache-2.0 license" in readmeText)

        val citationFile = root.resolve("CITATION.cff")
        assertTrue(Files.isRegularFile(citationFile), "Missing root CITATION.cff file")
        val citationText = readNormalizedUtf8(citationFile)
        assertTrue(
            Regex("""(?m)^cff-version:\s*1\.2\.0\s*$""").containsMatchIn(citationText),
            "CITATION.cff must declare cff-version: 1.2.0",
        )
        val citationVersion = Regex("""(?m)^version:\s*"?([^"\n]+)"?\s*$""").find(citationText)?.groupValues?.get(1)?.trim()
        assertEquals(
            expectedGradleVersion,
            citationVersion,
            "CITATION.cff version ($citationVersion) drifted from ReforgeVersion.DISPLAY_VERSION ($expectedGradleVersion)",
        )
        assertTrue(
            Regex("""(?m)^\s*-\s*family-names:\s*"Sun"\s*$""").containsMatchIn(citationText),
            "CITATION.cff must declare verified author family-names: \"Sun\"",
        )
        assertTrue(
            Regex("""(?m)^\s*given-names:\s*"Sijie"\s*$""").containsMatchIn(citationText),
            "CITATION.cff must declare verified author given-names: \"Sijie\"",
        )
        assertTrue(
            Regex("""(?m)^\s*alias:\s*"Fauston Morus"\s*$""").containsMatchIn(citationText),
            "CITATION.cff must preserve software copyright alias \"Fauston Morus\"",
        )
        assertTrue(
            "https://orcid.org/0009-0005-4950-8125" in citationText,
            "CITATION.cff must declare verified ORCID https://orcid.org/0009-0005-4950-8125",
        )
        assertTrue(
            "Nanjing Forestry University" in citationText,
            "CITATION.cff must declare verified affiliation Nanjing Forestry University",
        )
        assertFalse(
            "@" in citationText,
            "CITATION.cff must not contain any '@' email character",
        )
    }

    @Test
    fun trackedTextHasNoLocalPaths() {
        val root = findRepoRoot()
        val files = ProcessBuilder("git", "ls-files", "-z").directory(root.toFile())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val paths = files.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            .split('\u0000').filter(String::isNotEmpty)
        assertEquals(0, files.waitFor(), "Cannot enumerate tracked files")
        val declarations = setOf(
            ".gitignore", "AGENTS.md",
            "Engine/client/src/test/kotlin/com/rustedwarfare/reforge/client/UiP008007StorefrontAndVersionSyncGuardTest.kt",
        )
        assertTrue(paths.containsAll(declarations))
        val local = Regex("""46[3]48|\.codex[\\/]|RustedWarfare-Reforge-P\d+|[DEF]:[\\/]SteamLibrary""")
        val internalPath = Regex("""(?<![\w-])(?:Docs|\.scratch|TestLab)[\\/]""")
        val failures = mutableListOf<String>()
        for (path in paths) {
            val bytes = Files.readAllBytes(root.resolve(path))
            val text = when {
                bytes.size >= 2 && ((bytes[0] == (-2).toByte() && bytes[1] == (-1).toByte()) ||
                    (bytes[0] == (-1).toByte() && bytes[1] == (-2).toByte())) -> String(bytes, Charsets.UTF_16)
                bytes.contains(0.toByte()) -> continue
                else -> String(bytes, Charsets.UTF_8)
            }
            if (local.containsMatchIn(text) || (path !in declarations && internalPath.containsMatchIn(text))) {
                failures.add(path)
            }
        }
        assertTrue(failures.isEmpty(), "Local references in " + failures.size + " tracked files:\n" + failures.joinToString("\n"))
    }

    @Test
    fun `root AGENTS_md documents private directory boundaries while preserving internal workflow links`() {
        val root = findRepoRoot()
        val agentsText = readNormalizedUtf8(root.resolve("AGENTS.md"))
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
