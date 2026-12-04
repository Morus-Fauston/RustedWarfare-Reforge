package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ClientEvidence
import com.rustedwarfare.reforge.client.DemoStartupScreen
import com.rustedwarfare.reforge.client.UserSettingsCliOverrides
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.record
import java.nio.file.Path

fun main(args: Array<String>) {
    val codeLocation = Path.of(PcVisualAssetSettings::class.java.protectionDomain.codeSource.location.toURI())
    val applicationRoot = PcVisualAssetPaths.applicationRoot(codeLocation, Path.of(""))
    val portableMode = PcVisualAssetPaths.isPortableMode(applicationRoot)
    val effectiveLocalAppData = PcVisualAssetPaths.effectiveLocalAppData(applicationRoot, System.getenv("LOCALAPPDATA"))
    if (portableMode && effectiveLocalAppData != null) {
        java.nio.file.Files.createDirectories(Path.of(effectiveLocalAppData))
    }
    val userBase = PcVisualAssetPaths.userBase(effectiveLocalAppData, System.getProperty("user.home"))
    val sceneRoot = applicationRoot.resolve(if (codeLocation.fileName.toString().endsWith(".jar", ignoreCase = true))
        "test-scenarios/scenarios" else "SimulationTest/public/scenarios")
    val parsedOptions = WindowsLaunchOptions.parse(args, Path.of(""), sceneRoot.resolve("phase-six-a-json.json"))
    val options = PcVisualAssetPaths.applyPortableBundledVisualDefaults(parsedOptions, applicationRoot, portableMode)
    val runId = options.runId
    val visualSettings = PcVisualAssetSettings(VisualAssetSettingsStore(userBase.resolve("settings.properties")),
        userBase.resolve("cache"), applicationRoot, options)
    if (options.mode == "demo") {
        val output = options.evidence
        DemoEvidence(output).use { evidence ->
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle(options.title)
                setWindowedMode(1200, 893)
                setWindowSizeLimits(900, 670, -1, -1)
                setForegroundFPS(60); useVsync(true); disableAudio(true)
            }
            evidence.record("launch") { mapOf("args" to args.toList(), "output" to output.toString()) }
            try {
                Lwjgl3Application(DemoStartupScreen(evidence, visualSettings), config)
                evidence.record("process-completed") { mapOf("status" to "normal") }
            } catch (failure: Throwable) {
                preserveFailure(failure) { evidence.record("process-failed") { mapOf("message" to failure.toString()) } }
                throw failure
            }
        }
        return
    }
    val inputs = requireNotNull(options.inputs)
    val output = options.evidence
    val diagnostics = if (options.diagnostics) JsonlEvidence(output, runId, inputs) else null
    diagnostics.use { sink ->
        val evidence = sink ?: ClientEvidence.NONE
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
            setForegroundFPS(60)
            useVsync(true)
            disableAudio(false)
        }
        evidence.record("launch") {
            mapOf("args" to args.toList(), "inputs" to inputs.toString(),
                "output" to output.toString(), "presentationStepsPerSecond" to 60, "coreDelta" to 1.0,
                "deltaUnit" to "sim-tick", "pacingIsOriginalGameFact" to false)
        }
        try {
            val userSettingsStore = UserSettingsStore(
                file = UserSettingsStore.desktopDefaultFile(effectiveLocalAppData, System.getProperty("user.home")),
                cliOverrides = UserSettingsCliOverrides(
                    language = options.cliLanguage,
                    themeId = options.cliThemeId,
                ),
            )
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
                hotspotSummaryPath = options.hotspotSummary)
            val client = if (sink == null) screen else WindowPerfSampling(screen, sink)
            val application = if (options.backgroundInput)
                BackgroundClientInput(client, output, runId, evidence, { screen.inputGeneration },
                    screen::deployProjectiles, screen::deploymentReceipt,
                    automationStatus = screen::automationStatus,
                    setCamera = screen::setCameraForAutomation)
            else client
            Lwjgl3Application(application, config)
            evidence.record("process-completed") { mapOf("status" to "normal") }
        } catch (failure: Throwable) {
            preserveFailure(failure) { evidence.record("process-failed") { mapOf("message" to failure.toString()) } }
            throw failure
        }
    }
}
