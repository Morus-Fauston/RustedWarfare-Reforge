package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.assets.VisualAssetSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for native Windows portable `.exe` (`jpackage --type app-image`) path resolution,
 * `userdata/` redirection, and bundled `Rusted Warfare/game-lib.jar` auto-detection (`ENG-P025-007`).
 */
class PcPortableModeTest {

    @Test
    fun `applicationRoot recognizes both Gradle lib jar and jpackage app jar layouts`() {
        val tmp = Files.createTempDirectory("reforge-app-root-")
        try {
            val workDir = tmp.resolve("cwd")
            val installDistJar = tmp.resolve("bundle-lib/lib/pc.jar")
            val jpackageJar = tmp.resolve("bundle-exe/app/pc.jar")
            val devClassesDir = tmp.resolve("Engine/pc/build/classes/kotlin/main")

            assertEquals(tmp.resolve("bundle-lib").normalize(), PcVisualAssetPaths.applicationRoot(installDistJar, workDir))
            assertEquals(tmp.resolve("bundle-exe").normalize(), PcVisualAssetPaths.applicationRoot(jpackageJar, workDir))
            assertEquals(workDir.normalize(), PcVisualAssetPaths.applicationRoot(devClassesDir, workDir))
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `portable mode redirects LOCALAPPDATA to sibling userdata via system property or marker file`() {
        val tmp = Files.createTempDirectory("reforge-portable-mode-")
        try {
            val externalLocalAppData = tmp.resolve("SystemLocalAppData").toString()

            // Non-portable by default when neither property nor marker exists
            assertFalse(PcVisualAssetPaths.isPortableMode(tmp, portableProperty = null))
            assertEquals(externalLocalAppData, PcVisualAssetPaths.effectiveLocalAppData(tmp, externalLocalAppData, portableProperty = null))

            // Marker file activates portable mode automatically (double-click native .exe)
            Files.writeString(tmp.resolve(PcVisualAssetPaths.PORTABLE_MARKER_FILE), "portable=true\n")
            assertTrue(PcVisualAssetPaths.isPortableMode(tmp, portableProperty = null))
            assertEquals(
                tmp.resolve("userdata").toAbsolutePath().normalize().toString(),
                PcVisualAssetPaths.effectiveLocalAppData(tmp, externalLocalAppData, portableProperty = null),
            )

            // Explicit -Dreforge.portable=false overrides marker file; -Dreforge.portable=true activates without marker
            assertFalse(PcVisualAssetPaths.isPortableMode(tmp, portableProperty = "false"))
            assertEquals(externalLocalAppData, PcVisualAssetPaths.effectiveLocalAppData(tmp, externalLocalAppData, portableProperty = "false"))

            Files.delete(tmp.resolve(PcVisualAssetPaths.PORTABLE_MARKER_FILE))
            assertTrue(PcVisualAssetPaths.isPortableMode(tmp, portableProperty = "true"))
            assertEquals(
                tmp.resolve("userdata").toAbsolutePath().normalize().toString(),
                PcVisualAssetPaths.effectiveLocalAppData(tmp, externalLocalAppData, portableProperty = "true"),
            )
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun `bundled Rusted Warfare game-lib jar auto-enables original visuals in portable mode unless CLI overrides`() {
        val tmp = Files.createTempDirectory("reforge-bundled-orig-")
        try {
            val baseOptions = WindowsLaunchOptions.parse(emptyArray(), tmp)

            // Without bundled game-lib.jar -> stays null (public placeholder)
            assertNull(PcVisualAssetPaths.detectBundledOriginalAssets(tmp))
            val publicRes = PcVisualAssetPaths.applyPortableBundledVisualDefaults(baseOptions, tmp, portableMode = true)
            assertNull(publicRes.visualSource)
            assertNull(publicRes.originalAssets)

            // Create sibling Rusted Warfare/game-lib.jar -> auto-activates ORIGINAL in portable mode
            val bundledDir = Files.createDirectories(tmp.resolve("Rusted Warfare"))
            Files.write(bundledDir.resolve("game-lib.jar"), byteArrayOf(0x50, 0x4B, 0x05, 0x06))
            assertEquals(bundledDir.toAbsolutePath().normalize(), PcVisualAssetPaths.detectBundledOriginalAssets(tmp))

            val autoOrig = PcVisualAssetPaths.applyPortableBundledVisualDefaults(baseOptions, tmp, portableMode = true)
            assertEquals(VisualAssetSource.ORIGINAL, autoOrig.visualSource)
            assertEquals(bundledDir.toAbsolutePath().normalize(), autoOrig.originalAssets)

            // Non-portable mode does NOT silently override
            val nonPortable = PcVisualAssetPaths.applyPortableBundledVisualDefaults(baseOptions, tmp, portableMode = false)
            assertNull(nonPortable.visualSource)

            // Explicit --visuals placeholder MUST override bundled original assets
            val explicitPlaceholder = WindowsLaunchOptions.parse(arrayOf("--visuals", "placeholder"), tmp)
            val keptPlaceholder = PcVisualAssetPaths.applyPortableBundledVisualDefaults(explicitPlaceholder, tmp, portableMode = true)
            assertEquals(VisualAssetSource.PLACEHOLDER, keptPlaceholder.visualSource)
            assertNull(keptPlaceholder.originalAssets)

            // Explicit --original-assets custom dir MUST win over bundled dir
            val customDir = tmp.resolve("OtherOrig")
            val explicitCustom = WindowsLaunchOptions.parse(arrayOf("--original-assets", customDir.toString()), tmp)
            val keptCustom = PcVisualAssetPaths.applyPortableBundledVisualDefaults(explicitCustom, tmp, portableMode = true)
            assertEquals(VisualAssetSource.ORIGINAL, keptCustom.visualSource)
            assertEquals(customDir.toAbsolutePath().normalize(), keptCustom.originalAssets)
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
