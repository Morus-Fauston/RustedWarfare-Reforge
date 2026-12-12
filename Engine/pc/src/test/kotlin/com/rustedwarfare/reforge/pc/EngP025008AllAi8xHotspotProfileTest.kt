package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.rustedwarfare.reforge.client.*
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*

/**
 * Real-OpenGL full-match 8x spectator pacing & 12-stage hotspot profiler reproducing the exact
 * maintainer playtest setup:
 * - Map: `[p6]Shore to Shore (6p).tmx` (fallback to built-in skirmish map when Steam absent)
 * - Mode: `STANDARD` win, `MEMORY` fog, `$4,000` starting credits, pure all-AI spectator (`8x`)
 * - Seats:
 *   - Seat 0: P1 Green AI 1 — `HARD`, Team A, Spawn 1
 *   - Seat 1: P2 Red AI 2 — `NORMAL`, Team B, Spawn 2
 *   - Seat 2: P4 Yellow AI 3 — `EASY`, Team B, Spawn 6
 *   - Seat 3: P3 Blue AI 4 — `EASY`, Team B, Spawn 4
 *
 * When `ENG_P025_HOTSPOT_PROFILE_DIR` is set, runs the full real-GL 60 FPS match until natural
 * match end (or `maxSteps` cap), writes `hotspot-summary.json` + `pacing-windows.txt`, and asserts:
 * - `dropsBelow7_5x == 0`
 * - `meanActualMultiplier >= 7.75`
 */
@Tag("gl-visual")
class EngP025008AllAi8xHotspotProfileTest {

    @Suppress("UNCHECKED_CAST")
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val buttons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(buttons[actionId], "Missing '$actionId' in uiButtons: ${buttons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    @Test
    fun realGlShoreToShoreAllAi8xFullMatchPacingAndHotspotGate() {
        val profileDirRaw = System.getProperty("eng.p025.hotspot.dir") ?: System.getenv("ENG_P025_HOTSPOT_PROFILE_DIR")
        val fullRun = !profileDirRaw.isNullOrBlank()
        val profileDir = if (fullRun) Path.of(profileDirRaw) else Files.createTempDirectory("p025-8x-quick-smoke-")
        Files.createDirectories(profileDir)
        val summaryPath = profileDir.resolve("hotspot-summary.json")

        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        val shoreTmx = steamRoot.resolve("assets/maps/skirmish/[p6]Shore to Shore (6p).tmx")
        val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(shoreTmx)
        val chosenTmx = if (hasSteam) shoreTmx else TilesetAtlasResolver.builtInSkirmishMaps().first().path

        val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
        val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

        val maxMatchSteps = (System.getProperty("eng.p025.hotspot.maxSteps") ?: System.getenv("ENG_P025_HOTSPOT_MAX_STEPS"))
            ?.toLongOrNull()
            ?: if (fullRun) 120_000L else 1_800L
        val maxWallSeconds = (System.getProperty("eng.p025.hotspot.maxWallSec") ?: System.getenv("ENG_P025_HOTSPOT_MAX_WALL_SEC"))
            ?.toDoubleOrNull()
            ?: if (fullRun) 260.0 else 15.0

        val savedLang = UiStrings.currentLanguage
        val pacingLines = mutableListOf<String>()
        val windowMultipliers = mutableListOf<Double>()
        var dropsBelow75 = 0
        var minMult = Double.POSITIVE_INFINITY
        var finalStep = 0L
        var matchFinished = false
        var peakLiveUnits = 0
        var peakDeadUnits = 0
        var maxFrameMs = 0.0

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
                if (hasSteam) backend.prepare(backend.initialSelection)
                val resPacks = if (hasSteam) {
                    listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                } else {
                    listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                }
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-p025-hotspot.json"))
                settingsStore.update {
                    it.copy(language = UiLanguage.ZH, themeId = BuiltInUiThemeId.DARK, enabledResourcePacks = resPacks)
                }
                val bootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = PcPlaybackSoundFactory(),
                    development = false,
                    initialContent = false,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStore,
                    hotspotSummaryPath = summaryPath,
                )

                val failure = AtomicReference<Throwable?>(null)
                var phase = 0
                var countdown = 0
                var matchStartNanos = 0L
                var lastSampledWallSec = -1.0
                var lastObservedMult: Double? = null
                var prevRenderEndNanos = 0L
                var windowMaxFrameMs = 0.0
                var windowMaxPending = 0.0

                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P025-008 Real-GL 8x All-AI Hotspot Profile")
                    setWindowedMode(1920, 1080)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(true)
                    setForegroundFPS(60)
                    disableAudio(false)
                }

                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        var frames = 0
                        override fun create() {
                            try {
                                bootstrap.create()
                                bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                                bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t); Gdx.app.exit()
                            }
                        }

                        override fun resize(width: Int, height: Int) {
                            try { bootstrap.resize(width, height) } catch (t: Throwable) { failure.compareAndSet(null, t); Gdx.app.exit() }
                        }

                        override fun render() {
                            try {
                                val frameStart = System.nanoTime()
                                bootstrap.render()
                                val frameEnd = System.nanoTime()
                                val frameMs = (frameEnd - frameStart) / 1_000_000.0
                                val intervalMs = if (prevRenderEndNanos > 0L) (frameEnd - prevRenderEndNanos) / 1_000_000.0 else 0.0
                                prevRenderEndNanos = frameEnd
                                frames++

                                when (phase) {
                                    0 -> {
                                        val st = bootstrap.automationStatus()
                                        if (st["visualBusy"] == true) return
                                        if (frames >= 4 && st["canStart"] == true) {
                                            clickUiButton(bootstrap, "lobby-spectator-toggle")
                                            clickUiButton(bootstrap, "lobby-add-seat")
                                            clickUiButton(bootstrap, "lobby-add-seat")
                                            val lobby = bootstrap.skirmishLobbyState
                                            lobby.fogMode = SkirmishFogMode.MEMORY
                                            lobby.startingCredits = SkirmishStartingCredits.CREDITS_4000
                                            // Match maintainer screenshot exactly:
                                            // 01: P1 Green HARD Team A Spawn 1
                                            // 02: P2 Red NORMAL Team B Spawn 2
                                            // 03: P4 Yellow EASY Team B Spawn 6 (or 3 on fallback)
                                            // 04: P3 Blue EASY Team B Spawn 4
                                            lobby.assignSeatColor(0, 0)
                                            lobby.assignSeatAiDifficulty(0, SkirmishAiDifficulty.HARD)
                                            lobby.assignSeatTeam(0, 0)
                                            lobby.assignSeatSpawnPoint(0, 1)

                                            lobby.assignSeatColor(1, 1)
                                            lobby.assignSeatAiDifficulty(1, SkirmishAiDifficulty.NORMAL)
                                            lobby.assignSeatTeam(1, 1)
                                            lobby.assignSeatSpawnPoint(1, 2)

                                            lobby.assignSeatColor(2, 3)
                                            lobby.assignSeatAiDifficulty(2, SkirmishAiDifficulty.EASY)
                                            lobby.assignSeatTeam(2, 1)
                                            lobby.assignSeatSpawnPoint(2, if (hasSteam) 6 else 3)

                                            lobby.assignSeatColor(3, 2)
                                            lobby.assignSeatAiDifficulty(3, SkirmishAiDifficulty.EASY)
                                            lobby.assignSeatTeam(3, 1)
                                            lobby.assignSeatSpawnPoint(3, 4)
                                            phase = 1; countdown = 3
                                        }
                                    }
                                    1 -> if (--countdown <= 0) {
                                        clickUiButton(bootstrap, "start-match")
                                        phase = 2; countdown = 0
                                    }
                                    2 -> {
                                        countdown++
                                        val sess = bootstrap.activeMatchSession
                                        if (sess != null && sess.isOpen) {
                                            clickUiButton(bootstrap, "set-speed:8")
                                            matchStartNanos = System.nanoTime()
                                            windowMaxFrameMs = 0.0
                                            windowMaxPending = 0.0
                                            lastObservedMult = null
                                            phase = 3
                                        } else if (countdown > 600) {
                                            error("Timed out opening match")
                                        }
                                    }
                                    else -> {
                                        val sess = bootstrap.activeMatchSession
                                        val st = bootstrap.automationStatus()
                                        val stepIdx = (st["stepIndex"] as? Number)?.toLong() ?: 0L
                                        val pending = (st["pendingSteps"] as? Number)?.toDouble() ?: 0.0
                                        val actualMult = (st["actualMultiplier"] as? Number)?.toDouble()
                                        finalStep = stepIdx
                                        if (frameMs > windowMaxFrameMs) windowMaxFrameMs = frameMs
                                        if (frameMs > maxFrameMs) maxFrameMs = frameMs
                                        if (pending > windowMaxPending) windowMaxPending = pending

                                        val wallSec = (System.nanoTime() - matchStartNanos) / 1_000_000_000.0
                                        // Record each fresh 0.5s OfflineStepClock measurement window
                                        if (actualMult != null && actualMult > 0.0 && (lastObservedMult == null || actualMult != lastObservedMult || wallSec - lastSampledWallSec >= 0.55)) {
                                            lastObservedMult = actualMult
                                            lastSampledWallSec = wallSec
                                            val obs = sess?.observation
                                            val live = obs?.units?.count { it.alive } ?: 0
                                            val dead = obs?.units?.count { !it.alive } ?: 0
                                            if (live > peakLiveUnits) peakLiveUnits = live
                                            if (dead > peakDeadUnits) peakDeadUnits = dead
                                            windowMultipliers += actualMult
                                            val dropped = actualMult < 7.5
                                            if (dropped) dropsBelow75++
                                            if (actualMult < minMult) minMult = actualMult
                                            val tag = if (dropped) "DROP<7.5x" else "OK"
                                            pacingLines += String.format(
                                                Locale.ROOT,
                                                "t=%6.2fs | step=%6d | mult=%5.2fx [%s] | live=%3d dead=%3d | winMaxFrame=%5.2fms | interval=%5.2fms | winMaxPending=%5.2f",
                                                wallSec, stepIdx, actualMult, tag, live, dead, windowMaxFrameMs, intervalMs, windowMaxPending,
                                            )
                                            windowMaxFrameMs = 0.0
                                            windowMaxPending = 0.0
                                        }

                                        val finished = sess == null || sess.isMatchFinished
                                        if (finished || stepIdx >= maxMatchSteps || wallSec >= maxWallSeconds) {
                                            matchFinished = finished
                                            Gdx.app.exit()
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t); Gdx.app.exit()
                            }
                        }

                        override fun dispose() {
                            try { bootstrap.dispose() } catch (t: Throwable) { failure.compareAndSet(null, t) }
                        }
                    },
                    cfg,
                )
                failure.get()?.let { throw it }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
            OutGameMapCatalog.configureDirectories(null, null)
            OutGameMapCatalog.invalidateCache()
            RealBiomeMapPreviewSynthesizer.clearCache()
        }

        val meanMult = if (windowMultipliers.isNotEmpty()) windowMultipliers.average() else 0.0
        val report = buildString {
            appendLine("=== ENG-P025-008 Real-GL 8x All-AI Pacing Report ===")
            appendLine("map=${chosenTmx.fileName} | matchFinished=$matchFinished | finalStep=$finalStep")
            appendLine("windows=${windowMultipliers.size} | dropsBelow7_5x=$dropsBelow75 | minMult=${"%.3f".format(Locale.ROOT, if (minMult.isFinite()) minMult else 0.0)}x | meanMult=${"%.3f".format(Locale.ROOT, meanMult)}x")
            appendLine("peakLiveUnits=$peakLiveUnits | peakDeadUnits=$peakDeadUnits | maxFrameMs=${"%.2f".format(Locale.ROOT, maxFrameMs)}ms")
            appendLine()
            appendLine("--- Drops < 7.5x ---")
            pacingLines.filter { "DROP<7.5x" in it }.forEach { appendLine(it) }
            appendLine()
            appendLine("--- All 0.5s Windows ---")
            pacingLines.forEach { appendLine(it) }
        }
        Files.writeString(profileDir.resolve("pacing-windows.txt"), report, StandardCharsets.UTF_8)

        if (fullRun) {
            assertTrue(windowMultipliers.isNotEmpty(), "Expected at least one 0.5s 8x pacing window")
            assertTrue(
                dropsBelow75 == 0 && meanMult >= 7.75,
                "8x pacing gate failed: dropsBelow7_5x=$dropsBelow75 (need 0), minMult=${"%.2f".format(Locale.ROOT, minMult)}x, meanMult=${"%.2f".format(Locale.ROOT, meanMult)}x (need >=7.75x), finalStep=$finalStep, matchFinished=$matchFinished — see ${profileDir.resolve("pacing-windows.txt")} and $summaryPath",
            )
        } else {
            // Cleanup temp quick smoke dir
            profileDir.toFile().deleteRecursively()
            assertTrue(finalStep >= 300L, "Quick smoke expected >= 300 steps, got $finalStep")
        }
    }
}
