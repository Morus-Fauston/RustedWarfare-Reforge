package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Files as GdxFiles
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Window
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3WindowAdapter
import com.badlogic.gdx.utils.Os
import com.badlogic.gdx.utils.SharedLibraryLoader
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.UserSettingsStore
import org.lwjgl.glfw.GLFWNativeWin32
import org.lwjgl.system.JNI
import org.lwjgl.system.windows.User32
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal object PcWindowIcons {
    private const val WIN32_ICON_SMALL: Long = 0L
    private const val WIN32_ICON_BIG: Long = 1L

    val CLASSPATH_ICON_PATHS: List<String> = listOf(
        "icons/app-icon-16.png",
        "icons/app-icon-24.png",
        "icons/app-icon-32.png",
        "icons/app-icon-48.png",
        "icons/app-icon-64.png",
        "icons/app-icon-128.png",
        "icons/app-icon-256.png",
    )

    fun applyTo(config: Lwjgl3ApplicationConfiguration, dropped: (Path) -> Unit = {}) {
        config.setWindowIcon(
            GdxFiles.FileType.Classpath,
            *CLASSPATH_ICON_PATHS.toTypedArray(),
        )
        config.setWindowListener(
            object : Lwjgl3WindowAdapter() {
                override fun filesDropped(files: Array<out String>) {
                    for (file in files) dropped(Path.of(file))
                }

                override fun created(window: Lwjgl3Window) {
                    // Sync Win32 window-class HICON BEFORE ShowWindow so Windows 11 taskbar never
                    // falls back to GLFW's default IDI_APPLICATION class icon while create() loads assets.
                    syncWin32WindowClassIcons(window.windowHandle, rebroadcastWmSetIcon = false)
                    window.postRunnable {
                        syncWin32WindowClassIcons(window.windowHandle, rebroadcastWmSetIcon = true)
                    }
                }
            },
        )
    }

    internal fun syncWin32WindowClassIcons(glfwWindowHandle: Long, rebroadcastWmSetIcon: Boolean): Boolean {
        if (SharedLibraryLoader.os != Os.Windows || glfwWindowHandle == 0L) return false
        return runCatching {
            val hwnd = GLFWNativeWin32.glfwGetWin32Window(glfwWindowHandle)
            if (hwnd == 0L) return@runCatching false
            val sendMsg = User32.Functions.SendMessage
            val bigIcon = JNI.callPPPP(hwnd, User32.WM_GETICON, WIN32_ICON_BIG, 0L, sendMsg)
            val smallIcon = JNI.callPPPP(hwnd, User32.WM_GETICON, WIN32_ICON_SMALL, 0L, sendMsg)
            val effectiveBig = if (bigIcon != 0L) bigIcon else smallIcon
            val effectiveSmall = if (smallIcon != 0L) smallIcon else bigIcon
            if (effectiveBig == 0L && effectiveSmall == 0L) return@runCatching false
            if (effectiveBig != 0L) {
                User32.SetClassLongPtr(hwnd, User32.GCL_HICON, effectiveBig)
            }
            if (effectiveSmall != 0L) {
                User32.SetClassLongPtr(hwnd, User32.GCL_HICONSM, effectiveSmall)
            }
            if (rebroadcastWmSetIcon) {
                if (effectiveBig != 0L) {
                    JNI.callPPPP(hwnd, User32.WM_SETICON, WIN32_ICON_BIG, effectiveBig, sendMsg)
                }
                if (effectiveSmall != 0L) {
                    JNI.callPPPP(hwnd, User32.WM_SETICON, WIN32_ICON_SMALL, effectiveSmall, sendMsg)
                }
            }
            true
        }.getOrDefault(false)
    }
}

internal object PcCrashLogger {
    const val LATEST_FILE_NAME: String = "crash-latest.log"
    private const val MAX_HISTORY_FILES: Int = 10
    private val FILE_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

    fun crashLogDirectory(localAppData: String?, userHome: String): Path =
        (localAppData?.takeUnless { it.isBlank() }?.let(Path::of) ?: Path.of(userHome).resolve("AppData/Local"))
            .resolve("RustedWarfare-Reforge")
            .toAbsolutePath()
            .normalize()

    @Synchronized
    fun writeCrashReport(
        directory: Path,
        failure: Throwable,
        threadName: String = Thread.currentThread().name,
        args: List<String> = emptyList(),
        version: String = ReforgeVersion.DISPLAY_VERSION,
        clock: Clock = Clock.systemUTC(),
    ): Path? = runCatching {
        val normalizedDir = directory.toAbsolutePath().normalize()
        Files.createDirectories(normalizedDir)
        val now = Instant.now(clock)
        val payload = buildString {
            appendLine("=== RustedWarfare-Reforge Crash Report ===")
            appendLine("timestampUtc=${now}")
            appendLine("version=$version")
            appendLine("thread=$threadName")
            appendLine("java=${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
            appendLine("os=${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})")
            appendLine("args=${args.joinToString(" ")}")
            appendLine("exception=${failure.javaClass.name}: ${failure.message ?: "(no message)"}")
            appendLine()
            appendLine(failure.stackTraceToString())
        }
        val latest = normalizedDir.resolve(LATEST_FILE_NAME)
        Files.writeString(latest, payload, StandardCharsets.UTF_8)
        val archived = uniqueArchivePath(normalizedDir, FILE_STAMP.format(now))
        Files.writeString(archived, payload, StandardCharsets.UTF_8)
        pruneHistory(normalizedDir)
        latest
    }.getOrNull()

    private fun uniqueArchivePath(directory: Path, stamp: String): Path {
        val base = directory.resolve("crash-$stamp.log")
        if (!Files.exists(base)) return base
        for (suffix in 1..99) {
            val candidate = directory.resolve("crash-$stamp-$suffix.log")
            if (!Files.exists(candidate)) return candidate
        }
        return base
    }

    private fun pruneHistory(directory: Path) {
        val history = Files.list(directory).use { stream ->
            stream.filter { path ->
                val name = path.fileName.toString()
                Files.isRegularFile(path) && name.startsWith("crash-") && name.endsWith(".log") && name != LATEST_FILE_NAME
            }.sorted(Comparator.comparing<Path, String> { it.fileName.toString() }.reversed()).toList()
        }
        if (history.size > MAX_HISTORY_FILES) {
            for (stale in history.drop(MAX_HISTORY_FILES)) {
                runCatching { Files.deleteIfExists(stale) }
            }
        }
    }

    fun emitStderrNotice(logPath: Path?, failure: Throwable) {
        val location = logPath?.toString() ?: "(failed to write crash-latest.log)"
        System.err.println(
            "[RustedWarfare-Reforge] Uncaught fatal error: ${failure.javaClass.name}: ${failure.message ?: "(no message)"}\n" +
                "[RustedWarfare-Reforge] Full crash report saved to: $location",
        )
    }
}

fun main(args: Array<String>) {
    val crashLogDir = AtomicReference(
        PcCrashLogger.crashLogDirectory(System.getenv("LOCALAPPDATA"), System.getProperty("user.home")),
    )
    val backgroundMode = AtomicBoolean(false)
    val argList = args.toList()
    val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        val written = PcCrashLogger.writeCrashReport(
            directory = crashLogDir.get(),
            failure = throwable,
            threadName = thread.name,
            args = argList,
        )
        if (!backgroundMode.get()) {
            PcCrashLogger.emitStderrNotice(written, throwable)
        }
        previousHandler?.uncaughtException(thread, throwable)
    }
    try {
        val codeLocation = Path.of(PcVisualAssetSettings::class.java.protectionDomain.codeSource.location.toURI())
        val applicationRoot = PcVisualAssetPaths.applicationRoot(codeLocation, Path.of(""))
        val portableMode = PcVisualAssetPaths.isPortableMode(applicationRoot)
        val effectiveLocalAppData = PcVisualAssetPaths.effectiveLocalAppData(applicationRoot, System.getenv("LOCALAPPDATA"))
        if (portableMode && effectiveLocalAppData != null) {
            Files.createDirectories(Path.of(effectiveLocalAppData))
        }
        crashLogDir.set(PcCrashLogger.crashLogDirectory(effectiveLocalAppData, System.getProperty("user.home")))
        val userBase = PcVisualAssetPaths.userBase(effectiveLocalAppData, System.getProperty("user.home"))
        val sceneRoot = applicationRoot.resolve(if (codeLocation.fileName.toString().endsWith(".jar", ignoreCase = true))
            "test-scenarios/scenarios" else "SimulationTest/public/scenarios")
        val parsedOptions = WindowsLaunchOptions.parse(args, Path.of(""), sceneRoot.resolve("phase-six-a-json.json"))
        val options = PcVisualAssetPaths.applyPortableBundledVisualDefaults(parsedOptions, applicationRoot, portableMode)
        backgroundMode.set(options.backgroundInput)
        val runId = options.runId
        val visualSettings = PcVisualAssetSettings(VisualAssetSettingsStore(userBase.resolve("settings.properties")),
            userBase.resolve("cache"), applicationRoot, options)
        val inputs = requireNotNull(options.inputs)
        val output = options.evidence
        val diagnostics = if (options.diagnostics) JsonlEvidence(output, runId, inputs) else null
        diagnostics.use { sink ->
            val capture = sink?.let { outputSink ->
                WindowEvidence(outputSink) { error ->
                    System.err.println("Diagnostic output failed: $error")
                }
            }
            val evidence = capture ?: ClientEvidence.NONE
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle(options.title)
                if (options.backgroundInput) {
                    setWindowedMode(options.backgroundWidth, options.backgroundHeight)
                    setInitialVisible(false)
                } else {
                    setWindowedMode(1200, 800)
                }
                setWindowSizeLimits(960, 640, -1, -1)
                setPauseWhenLostFocus(!options.backgroundInput)
                disableAudio(false)
            }
            evidence.record("launch") {
                mapOf("args" to argList, "inputs" to inputs.toString(),
                    "output" to output.toString(), "presentationStepsPerSecond" to 60, "coreDelta" to 1.0,
                    "deltaUnit" to "sim-tick", "pacingIsOriginalGameFact" to false)
            }
            try {
                val userSettingsStore = UserSettingsStore(
                    file = UserSettingsStore.desktopDefaultFile(effectiveLocalAppData, System.getProperty("user.home")),
                    cliOverrides = UserSettingsStore.CliOverrides(
                        language = options.cliLanguage,
                        themeId = options.cliThemeId,
                    ),
                )
                val fps = userSettingsStore.effective.frameRateLimit.fps
                config.setForegroundFPS(fps)
                config.useVsync(fps == 0)
                val directSetup = options.development || args.contains("--inputs") || options.skirmishMap != null || options.catalogSceneId != null
                val screen = BootstrapScreen(inputs, evidence,
                    visualSettings = visualSettings, soundFactory = PcPlaybackSoundFactory(),
                    testScenarioSeed = if (options.development) options.testScenarioSeed ?: sceneRoot.resolve("dual-ship-production.json") else null,
                    selectDefaultTestScenario = options.testScenarioSeed != null,
                    alternateStartSeed = options.testScenarioSeed?.resolveSibling("phase-six-a-spider-json.json"),
                    development = options.development, initialContent = directSetup,
                    openSetup = directSetup,
                    cameraStartSeed = sceneRoot.resolve("phase-seven-camera.json").takeIf { options.development },
                    touchControls = options.touchSimulation,
                    initialSkirmishMap = options.skirmishMap,
                    initialUiThemePacks = listOfNotNull(options.themePackDir),
                    initialCatalogSceneId = options.catalogSceneId,
                    userSettingsStore = userSettingsStore,
                    diagnosticsDirectory = userSettingsStore.file.resolveSibling("diagnostics"),
                    hotspotSummaryPath = options.hotspotSummary, initialReplay = options.replay)
                PcWindowIcons.applyTo(config) { path ->
                    screen.receiveExternalFile { desktopDocument(path) }
                }
                screen.openLogDirectory = { dir -> java.awt.Desktop.getDesktop().open(dir.toFile()) }
                if (!options.backgroundInput) screen.desktopWindow = PcWindowAndImeBridge()
                screen.applyDesktopLimit = { limit ->
                    com.badlogic.gdx.Gdx.graphics.setForegroundFPS(limit)
                    com.badlogic.gdx.Gdx.graphics.setVSync(limit == 0)
                }
                screen.chooseExternalFile = {
                    java.awt.EventQueue.invokeLater {
                        val picker = javax.swing.JFileChooser()
                        picker.fileFilter = javax.swing.filechooser.FileNameExtensionFilter(
                            "*.rwmod, *.zip, *.tmx, *.map, *.rwrereplay, *.cam.json", "rwmod", "zip", "tmx", "map", "rwrereplay", "json",
                        )
                        if (picker.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) {
                            val path = picker.selectedFile.toPath()
                            screen.receiveExternalFile { desktopDocument(path) }
                        }
                    }
                }
                val client = if (sink == null) screen else WindowPerfSampling(screen, evidence)
                val application = if (options.backgroundInput)
                    BackgroundClientInput(client, output, runId, evidence, { screen.inputGeneration },
                        screen::deployProjectiles, screen::deploymentReceipt,
                        automationStatus = screen::automationStatus,
                        setCamera = screen::setCameraForAutomation)
                else client
                try {
                    Lwjgl3Application(application, config)
                } catch (failure: Throwable) {
                    screen.logException(failure)
                    throw failure
                }
                evidence.record("process-completed") { mapOf("status" to "normal") }
                capture?.checkFailure()
            } catch (failure: Throwable) {
                preserveFailure(failure) { evidence.record("process-failed") { mapOf("message" to failure.toString()) } }
                throw failure
            }
        }
    } catch (failure: Throwable) {
        val written = PcCrashLogger.writeCrashReport(
            directory = crashLogDir.get(),
            failure = failure,
            threadName = Thread.currentThread().name,
            args = argList,
        )
        if (!backgroundMode.get()) {
            PcCrashLogger.emitStderrNotice(written, failure)
        }
        throw failure
    }
}

internal fun desktopDocument(path: Path): com.rustedwarfare.reforge.client.BootstrapScreen.ExternalDocument {
    val name = path.fileName.toString()
    return com.rustedwarfare.reforge.client.BootstrapScreen.ExternalDocument(name, { Files.newInputStream(path) }) {
        if (!name.endsWith(".tmx", ignoreCase = true)) {
            null
        } else {
            val companion = path.resolveSibling(name.substringBeforeLast('.') + "_map.png")
            if (Files.isRegularFile(companion, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.newInputStream(companion) else null
        }
    }
}
