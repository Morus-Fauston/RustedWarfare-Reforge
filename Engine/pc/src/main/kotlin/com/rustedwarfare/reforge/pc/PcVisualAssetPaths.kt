package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.assets.VisualAssetSource
import java.nio.file.Files
import java.nio.file.Path

internal object PcVisualAssetPaths {
    const val PORTABLE_PROPERTY: String = "reforge.portable"
    const val PORTABLE_MARKER_FILE: String = "portable.mode"
    const val PORTABLE_USERDATA_DIR: String = "userdata"
    const val BUNDLED_ORIGINAL_DIR: String = "Rusted Warfare"
    const val ORIGINAL_REQUIRED_JAR: String = "game-lib.jar"

    fun userBase(localAppData: String?, userHome: String): Path =
        (localAppData?.takeUnless { it.isBlank() }?.let(Path::of) ?: Path.of(userHome).resolve("AppData/Local"))
            .resolve("RustedWarfare-Reforge/visual-assets/v1").toAbsolutePath().normalize()

    /**
     * Resolves application root from a packaged JAR location:
     * - Gradle `installDist`: `<root>/lib/pc.jar` -> `<root>`
     * - JDK `jpackage --type app-image`: `<root>/app/pc.jar` -> `<root>`
     * - Development classes dir: falls back to [workingDirectory]
     */
    fun applicationRoot(codeLocation: Path, workingDirectory: Path): Path {
        val normalized = codeLocation.toAbsolutePath().normalize()
        val fileName = normalized.fileName?.toString().orEmpty()
        val parent = normalized.parent
        val parentName = parent?.fileName?.toString()
        val grandParent = parent?.parent
        val isPackagedJar = fileName.endsWith(".jar", ignoreCase = true) && (parentName == "lib" || parentName == "app")
        val resolved = if (isPackagedJar && grandParent != null) grandParent else workingDirectory
        return resolved.toAbsolutePath().normalize()
    }

    /**
     * Detects whether the launcher should run in self-contained portable mode:
     * - Explicit `-Dreforge.portable=true|false` takes precedence;
     * - Otherwise checks for sibling marker file `<applicationRoot>/portable.mode`.
     */
    fun isPortableMode(
        applicationRoot: Path,
        portableProperty: String? = System.getProperty(PORTABLE_PROPERTY),
    ): Boolean {
        val explicit = portableProperty?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            return explicit.equals("true", ignoreCase = true)
        }
        return Files.isRegularFile(applicationRoot.resolve(PORTABLE_MARKER_FILE))
    }

    /**
     * In portable mode redirects `LOCALAPPDATA` to `<applicationRoot>/userdata` (zero system-drive pollution);
     * otherwise returns [envLocalAppData] unchanged.
     */
    fun effectiveLocalAppData(
        applicationRoot: Path,
        envLocalAppData: String?,
        portableProperty: String? = System.getProperty(PORTABLE_PROPERTY),
    ): String? = if (isPortableMode(applicationRoot, portableProperty)) {
        applicationRoot.resolve(PORTABLE_USERDATA_DIR).toAbsolutePath().normalize().toString()
    } else {
        envLocalAppData
    }

    /** Detects a bundled original PC installation (`<applicationRoot>/Rusted Warfare/game-lib.jar`) when present. */
    fun detectBundledOriginalAssets(applicationRoot: Path): Path? {
        val candidate = applicationRoot.resolve(BUNDLED_ORIGINAL_DIR).toAbsolutePath().normalize()
        return candidate.takeIf { Files.isRegularFile(it.resolve(ORIGINAL_REQUIRED_JAR)) }
    }

    /**
     * When running in portable mode with no explicit CLI visual override (`--visuals` / `--original-assets`),
     * automatically activates bundled `<applicationRoot>/Rusted Warfare` if `game-lib.jar` is present.
     * Explicit `--visuals placeholder` or any CLI visual override always wins.
     */
    fun applyPortableBundledVisualDefaults(
        options: WindowsLaunchOptions,
        applicationRoot: Path,
        portableMode: Boolean,
    ): WindowsLaunchOptions {
        if (!portableMode || options.hasVisualOverride) return options
        val bundled = detectBundledOriginalAssets(applicationRoot) ?: return options
        return options.copy(
            visualSource = VisualAssetSource.ORIGINAL,
            originalAssets = bundled,
        )
    }
}
