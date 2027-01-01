package com.rustedwarfare.reforge.android

import android.content.res.AssetManager
import com.badlogic.gdx.backends.android.AndroidApplicationConfiguration
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.diagnostics.RuntimeMemoryTelemetry
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.audio.GdxPlaybackSoundFactory
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.assets.VisualAssetSettings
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
        Files.deleteIfExists(stampPath)
        purgeStaleTempFiles(normDest)
        val manifestText = manifestBytes.toString(Charsets.UTF_8)
        val lines = manifestText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(lines.isNotEmpty()) { "Empty $MANIFEST_ASSET" }
        for (line in lines) {
            checkLaunch()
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
        publishStamp(stampPath, manifestSha)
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
        Files.createDirectories(normDest)
        Files.deleteIfExists(stampPath)
        val digest = MessageDigest.getInstance("SHA-256")
        val zipStream = requireNotNull(openAsset(ZIP_ASSET))
        val buffer = ByteArray(65_536)
        ZipInputStream(zipStream.buffered(65_536)).use { zis ->
            while (true) {
                checkLaunch()
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val relPath = entry.name.replace('\\', '/')
                require(!relPath.contains("..") && !relPath.startsWith("/")) { "Illegal bundled original path: $relPath" }
                digest.update(relPath.toByteArray())
                digest.update(0)
                val target = normDest.resolve(relPath).normalize()
                require(target.startsWith(normDest)) { "Escaped bundled original destination path: $target" }
                Files.createDirectories(target.parent)
                Files.newOutputStream(target).buffered(65_536).use { out ->
                    while (true) {
                        checkLaunch()
                        val read = zis.read(buffer)
                        if (read <= 0) break
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                    }
                }
                zis.closeEntry()
            }
        }
        require(Files.isRegularFile(normDest.resolve("manifest.json"))) {
            "Bundled original visuals archive missing manifest.json"
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == expectedSha)
        publishStamp(stampPath, expectedSha)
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
    private val environment: BootstrapScreen.Environment,
    val diagnosticsDirectory: Path,
    private val benchmarkRoot: Path,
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

    // Always use the installed APK payload, even when a different menu pack is selected.
    fun loadBenchmarkPack(): com.rustedwarfare.reforge.client.assets.ContentPackChoice {
        val pack = when (val loaded = com.rustedwarfare.reforge.core.content.ContentLoader.loadContentPack(benchmarkRoot)) {
            is com.rustedwarfare.reforge.core.content.ContentResult.Success -> loaded.value
            is com.rustedwarfare.reforge.core.content.ContentResult.Failure -> error(loaded.error.describe())
        }
        return com.rustedwarfare.reforge.client.assets.ContentPackChoice(pack, pack.units.keys.first())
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
        diagnosticsDirectory = diagnosticsDirectory,
        environment = environment,
        benchmarkPack = ::loadBenchmarkPack,
        memoryTelemetry = ArtMemoryTelemetry(),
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
    /** Mirrors `android.view.InputDevice.SOURCE_KEYBOARD` (`0x00000101`). */
    const val SOURCE_KEYBOARD: Int = 0x00000101
    /** Mirrors `android.view.InputDevice.SOURCE_TOUCHSCREEN` (`0x00001002`). */
    const val SOURCE_TOUCHSCREEN: Int = 0x00001002
    /** Mirrors `android.view.InputDevice.SOURCE_MOUSE` (`0x00002002`). */
    const val SOURCE_MOUSE: Int = 0x00002002
    /** Mirrors `android.view.InputDevice.SOURCE_STYLUS` (`0x00004002`). */
    const val SOURCE_STYLUS: Int = 0x00004002
    /** Mirrors `android.view.InputDevice.SOURCE_MOUSE_RELATIVE` (`0x00020004`). */
    const val SOURCE_MOUSE_RELATIVE: Int = 0x00020004
    /** Mirrors `android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC` (`2`). */
    const val KEYBOARD_TYPE_ALPHABETIC: Int = 2

    /** Mirrors `android.view.MotionEvent` tool type constants. */
    const val TOOL_TYPE_UNKNOWN: Int = 0
    const val TOOL_TYPE_FINGER: Int = 1
    const val TOOL_TYPE_STYLUS: Int = 2
    const val TOOL_TYPE_MOUSE: Int = 3
    const val TOOL_TYPE_ERASER: Int = 4

    /** Mirrors `android.view.MotionEvent` masked action constants. */
    const val ACTION_DOWN: Int = 0
    const val ACTION_UP: Int = 1
    const val ACTION_MOVE: Int = 2
    const val ACTION_CANCEL: Int = 3
    const val ACTION_POINTER_DOWN: Int = 5
    const val ACTION_HOVER_MOVE: Int = 7
    const val ACTION_SCROLL: Int = 8
    const val ACTION_HOVER_ENTER: Int = 9
    const val ACTION_HOVER_EXIT: Int = 10
    const val ACTION_BUTTON_PRESS: Int = 11
    const val ACTION_BUTTON_RELEASE: Int = 12

    /** Mirrors `android.view.KeyEvent` system, volume, media, power, and navigation key codes. */
    const val KEYCODE_UNKNOWN: Int = 0
    const val KEYCODE_SOFT_LEFT: Int = 1
    const val KEYCODE_SOFT_RIGHT: Int = 2
    const val KEYCODE_HOME: Int = 3
    const val KEYCODE_BACK: Int = 4
    const val KEYCODE_CALL: Int = 5
    const val KEYCODE_ENDCALL: Int = 6
    const val KEYCODE_VOLUME_UP: Int = 24
    const val KEYCODE_VOLUME_DOWN: Int = 25
    const val KEYCODE_POWER: Int = 26
    const val KEYCODE_CAMERA: Int = 27
    const val KEYCODE_HEADSETHOOK: Int = 79
    const val KEYCODE_MENU: Int = 82
    const val KEYCODE_NOTIFICATION: Int = 83
    const val KEYCODE_SEARCH: Int = 84
    const val KEYCODE_MEDIA_PLAY_PAUSE: Int = 85
    const val KEYCODE_MEDIA_STOP: Int = 86
    const val KEYCODE_MEDIA_NEXT: Int = 87
    const val KEYCODE_MEDIA_PREVIOUS: Int = 88
    const val KEYCODE_MEDIA_REWIND: Int = 89
    const val KEYCODE_MEDIA_FAST_FORWARD: Int = 90
    const val KEYCODE_MUTE: Int = 91
    const val KEYCODE_MEDIA_PLAY: Int = 126
    const val KEYCODE_MEDIA_PAUSE: Int = 127
    const val KEYCODE_MEDIA_CLOSE: Int = 128
    const val KEYCODE_MEDIA_EJECT: Int = 129
    const val KEYCODE_MEDIA_RECORD: Int = 130
    const val KEYCODE_VOLUME_MUTE: Int = 164
    const val KEYCODE_APP_SWITCH: Int = 187
    const val KEYCODE_ASSIST: Int = 219
    const val KEYCODE_BRIGHTNESS_DOWN: Int = 220
    const val KEYCODE_BRIGHTNESS_UP: Int = 221
    const val KEYCODE_MEDIA_AUDIO_TRACK: Int = 222
    const val KEYCODE_SLEEP: Int = 223
    const val KEYCODE_WAKEUP: Int = 224
    const val KEYCODE_MEDIA_TOP_MENU: Int = 226
    const val KEYCODE_VOICE_ASSIST: Int = 231
    const val KEYCODE_MEDIA_SKIP_FORWARD: Int = 272
    const val KEYCODE_MEDIA_SKIP_BACKWARD: Int = 273
    const val KEYCODE_MEDIA_STEP_FORWARD: Int = 274
    const val KEYCODE_MEDIA_STEP_BACKWARD: Int = 275
    const val KEYCODE_SYSTEM_NAVIGATION_UP: Int = 280
    const val KEYCODE_SYSTEM_NAVIGATION_DOWN: Int = 281
    const val KEYCODE_SYSTEM_NAVIGATION_LEFT: Int = 282
    const val KEYCODE_SYSTEM_NAVIGATION_RIGHT: Int = 283
    const val KEYCODE_ALL_APPS: Int = 284

    fun hasMouseSource(sources: Int): Boolean =
        (sources and SOURCE_MOUSE) == SOURCE_MOUSE ||
            (sources and SOURCE_MOUSE_RELATIVE) == SOURCE_MOUSE_RELATIVE

    fun hasStylusSource(sources: Int): Boolean =
        (sources and SOURCE_STYLUS) == SOURCE_STYLUS

    fun isTouchOrStylusToolType(toolType: Int): Boolean =
        toolType == TOOL_TYPE_FINGER ||
            toolType == TOOL_TYPE_STYLUS ||
            toolType == TOOL_TYPE_ERASER

    fun isSystemControlKey(keyCode: Int): Boolean = when (keyCode) {
        KEYCODE_UNKNOWN,
        KEYCODE_SOFT_LEFT,
        KEYCODE_SOFT_RIGHT,
        KEYCODE_HOME,
        KEYCODE_BACK,
        KEYCODE_CALL,
        KEYCODE_ENDCALL,
        KEYCODE_VOLUME_UP,
        KEYCODE_VOLUME_DOWN,
        KEYCODE_POWER,
        KEYCODE_CAMERA,
        KEYCODE_HEADSETHOOK,
        KEYCODE_MENU,
        KEYCODE_NOTIFICATION,
        KEYCODE_SEARCH,
        in KEYCODE_MEDIA_PLAY_PAUSE..KEYCODE_MUTE,
        in KEYCODE_MEDIA_PLAY..KEYCODE_MEDIA_RECORD,
        KEYCODE_VOLUME_MUTE,
        KEYCODE_APP_SWITCH,
        in KEYCODE_ASSIST..KEYCODE_WAKEUP,
        KEYCODE_MEDIA_TOP_MENU,
        KEYCODE_VOICE_ASSIST,
        in KEYCODE_MEDIA_SKIP_FORWARD..KEYCODE_MEDIA_STEP_BACKWARD,
        in KEYCODE_SYSTEM_NAVIGATION_UP..KEYCODE_ALL_APPS,
        -> true
        else -> false
    }

    fun isGameplayOrDesktopKeyboardEvent(keyCode: Int, device: AndroidInputDeviceSnapshot?): Boolean {
        if (device == null || device.isVirtual) return false
        val isAlphabeticKeyboard = (device.sources and SOURCE_KEYBOARD) == SOURCE_KEYBOARD &&
            device.keyboardType == KEYBOARD_TYPE_ALPHABETIC
        return isAlphabeticKeyboard && !isSystemControlKey(keyCode)
    }

    fun isExternalMouseOrKeyboard(device: AndroidInputDeviceSnapshot): Boolean {
        if (device.isVirtual) return false
        val hasMouse = hasMouseSource(device.sources) && !hasStylusSource(device.sources)
        val hasPhysicalKeyboard = (device.sources and SOURCE_KEYBOARD) == SOURCE_KEYBOARD &&
            device.keyboardType == KEYBOARD_TYPE_ALPHABETIC
        return hasMouse || hasPhysicalKeyboard
    }

    fun hasExternalMouseOrKeyboard(devices: Iterable<AndroidInputDeviceSnapshot>): Boolean =
        devices.any(::isExternalMouseOrKeyboard)
}

/**
 * Pure, allocation-free live event-source state machine driving `InputControlMode.AUTO` on Android:
 * - Starts in touch mode (`desktopModeActive = false`) regardless of static attached magnetic
 *   keyboard covers or `SOURCE_MOUSE` stylus driver layers, so tablet first-launch touch onboarding
 *   is never suppressed by passive peripherals.
 * - Finger (`TOOL_TYPE_FINGER`) and active stylus/eraser (`TOOL_TYPE_STYLUS`, `TOOL_TYPE_ERASER`)
 *   contacts immediately switch to / remain in touch mode (`desktopModeActive = false`).
 * - Real non-virtual external mouse actions (`TOOL_TYPE_MOUSE`, or non-stylus `SOURCE_MOUSE` /
 *   `SOURCE_MOUSE_RELATIVE` move/click/hover/scroll) and non-system key presses on a physical
 *   alphabetic keyboard switch to desktop mode (`desktopModeActive = true`).
 * - Unplugging all external mouse/keyboard devices automatically falls back to touch mode.
 */
internal class AndroidAutoInputSourceTracker {
    var desktopModeActive: Boolean = false
        private set

    fun reset() {
        desktopModeActive = false
    }

    fun onInputDevicesChanged(connectedDevices: Iterable<AndroidInputDeviceSnapshot>): Boolean {
        if (desktopModeActive && !AndroidExternalInputDetector.hasExternalMouseOrKeyboard(connectedDevices)) {
            desktopModeActive = false
        }
        return desktopModeActive
    }

    inline fun onMotionEvent(
        actionMasked: Int,
        source: Int,
        isVirtualDevice: Boolean,
        pointerCount: Int,
        pointerToolTypeAt: (Int) -> Int,
    ): Boolean {
        if (actionMasked == AndroidExternalInputDetector.ACTION_CANCEL) {
            return desktopModeActive
        }
        var anyTouchOrStylusTool = false
        var anyMouseTool = false
        for (i in 0 until pointerCount) {
            val tool = pointerToolTypeAt(i)
            if (AndroidExternalInputDetector.isTouchOrStylusToolType(tool)) {
                anyTouchOrStylusTool = true
            } else if (tool == AndroidExternalInputDetector.TOOL_TYPE_MOUSE) {
                anyMouseTool = true
            }
        }
        val activeContactOrHover = actionMasked == AndroidExternalInputDetector.ACTION_DOWN ||
            actionMasked == AndroidExternalInputDetector.ACTION_POINTER_DOWN ||
            actionMasked == AndroidExternalInputDetector.ACTION_MOVE ||
            actionMasked == AndroidExternalInputDetector.ACTION_HOVER_ENTER ||
            actionMasked == AndroidExternalInputDetector.ACTION_HOVER_MOVE ||
            actionMasked == AndroidExternalInputDetector.ACTION_BUTTON_PRESS
        val isTouchScreenWithoutMouseTool = !anyMouseTool &&
            (source and AndroidExternalInputDetector.SOURCE_TOUCHSCREEN) == AndroidExternalInputDetector.SOURCE_TOUCHSCREEN &&
            !AndroidExternalInputDetector.hasMouseSource(source)
        if (anyTouchOrStylusTool || AndroidExternalInputDetector.hasStylusSource(source) || isTouchScreenWithoutMouseTool) {
            if (activeContactOrHover) {
                desktopModeActive = false
            }
            return desktopModeActive
        }
        if (!isVirtualDevice) {
            val activeMouseAction = activeContactOrHover ||
                actionMasked == AndroidExternalInputDetector.ACTION_SCROLL
            if (activeMouseAction && (anyMouseTool || AndroidExternalInputDetector.hasMouseSource(source))) {
                desktopModeActive = true
            }
        }
        return desktopModeActive
    }

    fun onMotionEvent(
        actionMasked: Int,
        source: Int,
        isVirtualDevice: Boolean,
        pointerToolTypes: IntArray,
    ): Boolean = onMotionEvent(
        actionMasked = actionMasked,
        source = source,
        isVirtualDevice = isVirtualDevice,
        pointerCount = pointerToolTypes.size,
    ) { idx -> pointerToolTypes[idx] }

    fun onKeyDown(keyCode: Int, device: AndroidInputDeviceSnapshot?): Boolean {
        if (AndroidExternalInputDetector.isGameplayOrDesktopKeyboardEvent(keyCode, device)) {
            desktopModeActive = true
        }
        return desktopModeActive
    }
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
        environment: BootstrapScreen.Environment = BootstrapScreen.Environment("Android", "Android", "Unknown"),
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
            defaultPackRoot = packagedBasePackRoot.toAbsolutePath().normalize(),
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
            environment = environment,
            diagnosticsDirectory = normFiles.resolve("diagnostics"),
            benchmarkRoot = normBasePack,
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

/** ART exposes process-wide GC counters; process bytes are not a render-thread allocation metric. */
internal class ArtMemoryTelemetry(
    private val stat: (String) -> String? = { android.os.Debug.getRuntimeStat(it) },
) : RuntimeMemoryTelemetry {
    override val minPollNanos = 500_000_000L
    override val allocationAvailable = false
    override fun currentThreadAllocatedBytes(): Long? = null
    override fun totalGcCountAndTimeMs() = counters("art.gc.gc-count", "art.gc.gc-time")
    override fun blockingGcCountAndTimeMs() = counters("art.gc.blocking-gc-count", "art.gc.blocking-gc-time")

    private fun counters(count: String, time: String): Pair<Long, Long>? = runCatching {
        val n = stat(count)?.toLongOrNull() ?: return null
        val ms = stat(time)?.toLongOrNull() ?: return null
        if (n >= 0 && ms >= 0) n to ms else null
    }.getOrNull()
}
