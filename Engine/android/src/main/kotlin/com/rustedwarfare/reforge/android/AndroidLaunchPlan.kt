package com.rustedwarfare.reforge.android

import android.content.res.AssetManager
import com.badlogic.gdx.backends.android.AndroidApplicationConfiguration
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ClientEvidence
import com.rustedwarfare.reforge.client.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.GdxPlaybackSoundFactory
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.VisualAssetSettings
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Installs the staged public default base content pack (`DefaultBaseContentPack`: `reforge:core`)
 * into an app-private directory separate from `owned-sandbox-v1` so existing `SandboxAssetFiles`
 * checks remain untouched (`ENG-P018-008`, `ENG-P021-006`).
 */
internal object AndroidDefaultBasePackAssets {
    private const val ASSET_ROOT = "default-base-pack"
    private const val MANIFEST_ASSET = "$ASSET_ROOT/asset-manifest.txt"
    private const val STAMP_FILE = ".installed-manifest.sha256"

    fun install(assets: AssetManager, destinationRoot: File): Path =
        installFromStreams(
            destinationRoot = destinationRoot.toPath(),
            openAsset = { assetPath -> assets.open(assetPath) },
        )

    internal fun installFromStreams(
        destinationRoot: Path,
        openAsset: (String) -> InputStream,
    ): Path {
        val normDest = destinationRoot.toAbsolutePath().normalize()
        Files.createDirectories(normDest)
        val manifestBytes = openAsset(MANIFEST_ASSET).use { it.readBytes() }
        val manifestSha = sha256Hex(manifestBytes)
        val packDir = normDest.resolve(DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH).normalize()
        val stampPath = normDest.resolve(STAMP_FILE)
        if (Files.isRegularFile(stampPath) && Files.isRegularFile(packDir.resolve("pack.json"))) {
            val savedStamp = runCatching { Files.readAllBytes(stampPath).toString(Charsets.UTF_8).trim() }.getOrNull()
            if (savedStamp == manifestSha) {
                return packDir
            }
        }
        purgeStaleTempFiles(normDest)
        val manifestText = manifestBytes.toString(Charsets.UTF_8)
        val lines = manifestText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(lines.isNotEmpty()) { "Empty $MANIFEST_ASSET" }
        for (line in lines) {
            val parts = line.split('\t')
            require(parts.size == 3) { "Malformed default base pack manifest entry: $line" }
            val relPath = parts[0]
            val expectedBytes = parts[1].toInt()
            val expectedSha = parts[2]
            require(!relPath.contains("..") && !relPath.startsWith("/")) { "Illegal asset path: $relPath" }
            val target = normDest.resolve(relPath).normalize()
            require(target.startsWith(normDest)) { "Escaped destination path: $target" }
            if (Files.isRegularFile(target) && Files.size(target) == expectedBytes.toLong()) {
                val existingSha = runCatching { sha256Hex(Files.readAllBytes(target)) }.getOrNull()
                if (existingSha == expectedSha) continue
            }
            val raw = openAsset("$ASSET_ROOT/$relPath").use { it.readBytes() }
            require(raw.size == expectedBytes && sha256Hex(raw) == expectedSha) {
                "Default base pack asset integrity mismatch: $relPath"
            }
            Files.createDirectories(target.parent)
            if (Files.exists(target)) {
                val tmp = target.parent.resolve("${target.fileName}.tmp-${System.nanoTime()}")
                Files.write(tmp, raw)
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.write(target, raw)
            }
        }
        Files.write(stampPath, (manifestSha + "\n").toByteArray(Charsets.UTF_8))
        return packDir
    }

    private fun purgeStaleTempFiles(root: Path) {
        if (!Files.isDirectory(root)) return
        runCatching {
            Files.walk(root).use { stream ->
                val stale = stream.filter { p ->
                    Files.isRegularFile(p) && p.fileName?.toString()?.contains(".tmp-") == true
                }.collect(java.util.stream.Collectors.toList())
                stale.forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/**
 * Optional local-only bundled original visual & map pack installer.
 * Default public APKs do not package `bundled-original-visuals.zip` and this returns `null` immediately.
 * Uses a single sequential ZIP stream on first install and an O(1) SHA-256 stamp on subsequent starts.
 */
internal object AndroidBundledOriginalVisualsAssets {
    private const val ZIP_ASSET = "bundled-original-visuals.zip"
    private const val SHA_ASSET = "bundled-original-visuals.sha256"
    private const val STAMP_FILE = ".installed-bundle.sha256"

    fun installIfPresent(assets: AssetManager, destinationRoot: File): Path? =
        installFromStreamsIfPresent(
            destinationRoot = destinationRoot.toPath(),
            openAsset = { assetPath ->
                try {
                    assets.open(assetPath)
                } catch (_: java.io.FileNotFoundException) {
                    null
                }
            },
        )

    internal fun installFromStreamsIfPresent(
        destinationRoot: Path,
        openAsset: (String) -> InputStream?,
    ): Path? {
        val shaStream = openAsset(SHA_ASSET) ?: return null
        val expectedSha = shaStream.use { it.readBytes().toString(Charsets.UTF_8).trim() }
        if (expectedSha.isEmpty()) return null
        val normDest = destinationRoot.toAbsolutePath().normalize()
        val stampPath = normDest.resolve(STAMP_FILE)
        if (Files.isRegularFile(stampPath) && Files.isRegularFile(normDest.resolve("manifest.json"))) {
            val savedStamp = runCatching { Files.readAllBytes(stampPath).toString(Charsets.UTF_8).trim() }.getOrNull()
            if (savedStamp == expectedSha) {
                return normDest
            }
        }
        val zipStream = openAsset(ZIP_ASSET) ?: return null
        Files.createDirectories(normDest)
        val buffer = ByteArray(65_536)
        ZipInputStream(zipStream.buffered(65_536)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val relPath = entry.name.replace('\\', '/')
                require(!relPath.contains("..") && !relPath.startsWith("/")) { "Illegal bundled original path: $relPath" }
                val target = normDest.resolve(relPath).normalize()
                require(target.startsWith(normDest)) { "Escaped bundled original destination path: $target" }
                Files.createDirectories(target.parent)
                Files.newOutputStream(target).buffered(65_536).use { out ->
                    while (true) {
                        val read = zis.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                    }
                }
                zis.closeEntry()
            }
        }
        require(Files.isRegularFile(normDest.resolve("manifest.json"))) {
            "Bundled original visuals archive missing manifest.json"
        }
        Files.write(stampPath, (expectedSha + "\n").toByteArray(Charsets.UTF_8))
        return normDest
    }
}

/**
 * Pure, host-testable startup configuration resolved for [AndroidLauncher] (`ENG-P018-008`).
 *
 * Production defaults:
 * - `disableAudio = false`, `useImmersiveMode = true`
 * - `initialContent = false`, `openSetup = false` (unified `AppShell` `OutGameRoute.MAIN_MENU` -> `SKIRMISH_LOBBY` -> `SETTINGS`, restoring saved pack stacks and allowing default skirmish map launch)
 * - `evidence = ClientEvidence.NONE` (`androidEvidence == null`, zero per-tick `PlayerObservation` JSONL serialization or `flush()`)
 * - `userSettingsStore` + `visualSettings` (`AndroidVisualAssetSettings`) wired
 * - `initialRoot` aligned to [DefaultBaseContentPack] (`reforge-core`, 112 standard skirmish units / 115 declarations)
 */
internal class ResolvedAndroidLaunch(
    val initialRoot: Path,
    val evidence: ClientEvidence,
    val androidEvidence: AndroidEvidence?,
    val userSettingsStore: UserSettingsStore,
    val visualSettings: VisualAssetSettings,
    val development: Boolean,
    val initialContent: Boolean,
    val openSetup: Boolean,
    val disableAudio: Boolean,
    val useImmersiveMode: Boolean,
) {
    fun applyGdxConfig(config: AndroidApplicationConfiguration): AndroidApplicationConfiguration = config.apply {
        disableAudio = this@ResolvedAndroidLaunch.disableAudio
        useImmersiveMode = this@ResolvedAndroidLaunch.useImmersiveMode
    }

    fun createBootstrapScreen(
        soundFactory: PlaybackSoundFactory = GdxPlaybackSoundFactory,
    ): BootstrapScreen = BootstrapScreen(
        initialRoot = initialRoot,
        evidence = evidence,
        touchControls = true,
        visualSettings = visualSettings,
        soundFactory = soundFactory,
        development = development,
        initialContent = initialContent,
        openSetup = openSetup,
        userSettingsStore = userSettingsStore,
        isAndroidPlatform = true,
    )
}

/**
 * Pure host-testable snapshot of an Android `InputDevice` for external mouse / physical keyboard
 * detection (`ENG-P024-009` / `ADR-020`).
 */
internal data class AndroidInputDeviceSnapshot(
    val id: Int,
    val isVirtual: Boolean,
    val sources: Int,
    val keyboardType: Int,
)

internal object AndroidExternalInputDetector {
    /** Mirrors `android.view.InputDevice.SOURCE_MOUSE` (`0x00002002`). */
    const val SOURCE_MOUSE: Int = 0x00002002
    /** Mirrors `android.view.InputDevice.SOURCE_MOUSE_RELATIVE` (`0x00020004`). */
    const val SOURCE_MOUSE_RELATIVE: Int = 0x00020004
    /** Mirrors `android.view.InputDevice.SOURCE_KEYBOARD` (`0x00000101`). */
    const val SOURCE_KEYBOARD: Int = 0x00000101
    /** Mirrors `android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC` (`2`). */
    const val KEYBOARD_TYPE_ALPHABETIC: Int = 2

    fun isExternalMouseOrKeyboard(device: AndroidInputDeviceSnapshot): Boolean {
        if (device.isVirtual) return false
        val hasMouse = (device.sources and SOURCE_MOUSE) == SOURCE_MOUSE ||
            (device.sources and SOURCE_MOUSE_RELATIVE) == SOURCE_MOUSE_RELATIVE
        val hasPhysicalKeyboard = (device.sources and SOURCE_KEYBOARD) == SOURCE_KEYBOARD &&
            device.keyboardType == KEYBOARD_TYPE_ALPHABETIC
        return hasMouse || hasPhysicalKeyboard
    }

    fun hasExternalMouseOrKeyboard(devices: Iterable<AndroidInputDeviceSnapshot>): Boolean =
        devices.any(::isExternalMouseOrKeyboard)
}

internal object AndroidLaunchPlan {
    fun resolve(
        filesDir: Path,
        cacheDir: Path,
        runsParentDir: Path,
        packagedBasePackRoot: Path,
        legacySandboxRoot: Path,
        debuggable: Boolean,
        developmentExtra: Boolean = false,
        diagnosticsExtra: Boolean = false,
        flushEachObservationExtra: Boolean = false,
        openSetupExtra: Boolean = false,
        useLegacySandboxRootExtra: Boolean = false,
        bundledOriginalVisualsRoot: Path? = null,
    ): ResolvedAndroidLaunch {
        val normFiles = filesDir.toAbsolutePath().normalize()
        val normCache = cacheDir.toAbsolutePath().normalize()
        Files.createDirectories(normFiles)
        Files.createDirectories(normCache)

        val development = debuggable && developmentExtra
        val androidEvidence = if (diagnosticsExtra) {
            AndroidEvidence(
                parent = runsParentDir.toAbsolutePath().normalize().toFile(),
                flushEachObservation = flushEachObservationExtra,
            )
        } else {
            null
        }
        val effectiveEvidence: ClientEvidence = androidEvidence ?: ClientEvidence.NONE
        val userSettingsStore = UserSettingsStore(normFiles.resolve("settings.json"))
        val visualSettings = AndroidVisualAssetSettings(
            userSettingsStore = userSettingsStore,
            cacheRoot = normCache.resolve("visual-assets"),
            bundledOriginalVisualsRoot = bundledOriginalVisualsRoot,
        )
        val normBasePack = packagedBasePackRoot.toAbsolutePath().normalize()
        val normLegacy = legacySandboxRoot.toAbsolutePath().normalize()
        val basePackConfigured = userSettingsStore.effective.enabledContentPacks.lastOrNull() == DefaultBaseContentPack.ID
        val initialRoot = if (!useLegacySandboxRootExtra &&
            basePackConfigured &&
            Files.isRegularFile(normBasePack.resolve("pack.json"))
        ) {
            normBasePack
        } else {
            normLegacy
        }
        return ResolvedAndroidLaunch(
            initialRoot = initialRoot,
            evidence = effectiveEvidence,
            androidEvidence = androidEvidence,
            userSettingsStore = userSettingsStore,
            visualSettings = visualSettings,
            development = development,
            initialContent = openSetupExtra || useLegacySandboxRootExtra,
            openSetup = openSetupExtra,
            disableAudio = false,
            useImmersiveMode = true,
        )
    }
}
