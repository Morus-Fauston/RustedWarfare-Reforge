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

/**
 * Installs the staged public default base content pack (`DefaultBaseContentPack`: `reforge:core`)
 * into an app-private directory separate from `owned-sandbox-v1` so existing `SandboxAssetFiles`
 * checks remain untouched (`ENG-P018-008`, `ENG-P021-006`).
 */
internal object AndroidDefaultBasePackAssets {
    private const val ASSET_ROOT = "default-base-pack"
    private const val MANIFEST_ASSET = "$ASSET_ROOT/asset-manifest.txt"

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
        purgeStaleTempFiles(normDest)
        val manifestText = openAsset(MANIFEST_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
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
            val tmp = target.parent.resolve("${target.fileName}.tmp-${System.nanoTime()}")
            Files.write(tmp, raw)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
        return normDest.resolve(DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH).normalize()
    }

    private fun purgeStaleTempFiles(root: Path) {
        if (!Files.isDirectory(root)) return
        runCatching {
            Files.walk(root).use { stream ->
                stream.filter { p ->
                    Files.isRegularFile(p) && p.fileName?.toString()?.contains(".tmp-") == true
                }.toList().forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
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
    )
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
