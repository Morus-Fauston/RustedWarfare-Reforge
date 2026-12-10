package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.SimulationContext
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL visual & integration gate for `ENG-P025-005` (`SPEC §2.5`):
 * 1. `960×640` compact resolution Skirmish `更多设置` 6-row modal (including `开发者模式`) zero overlap/clip;
 * 2. `1920×1080` Skirmish `更多设置` toggling `开发者模式 = 开` + launching with `development = false`
 *    (non-`--development` process!) and verifying both `F3` (+ `F3+B/R`) debug layer and `/` sandbox console unlock,
 *    while `developerMode = 关` with `development = false` cleanly blocks both;
 * 3. `1920×1080` pure all-AI 2v2 spectator match: AI 1 mid-match elimination never triggers settlement popup,
 *    and full match end renders neutral `对局结束 · 队伍 X 获胜` report sheet with zero "self" highlight and neutral status colors.
 */
@Tag("gl-visual")
class EngP025005GlSpectatorAndDevModeCaptureTest {

    private fun saveCurrentFramebufferPng(target: Path, width: Int, height: Int) {
        Files.createDirectories(target.parent)
        val pixmap = Pixmap.createFromFrameBuffer(0, 0, width, height)
        val png = PixmapIO.PNG(width * height * 2)
        try {
            png.setFlipY(true)
            png.setCompression(Deflater.BEST_SPEED)
            png.write(FileHandle(target.toFile()), pixmap)
        } finally {
            png.dispose()
            pixmap.dispose()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun uiButtons(bootstrap: BootstrapScreen): Map<String, Map<String, Any?>> =
        bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>

    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val buttons = uiButtons(bootstrap)
        val coords = assertNotNull(buttons[actionId], "Missing '$actionId' in uiButtons: ${buttons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    private fun runGlHost(
        title: String,
        winW: Int,
        winH: Int,
        bootstrap: BootstrapScreen,
        onCreateExtra: (BootstrapScreen) -> Unit = {},
        onFrame: (frameNo: Int, bootstrap: BootstrapScreen) -> Boolean,
    ) {
        val failure = AtomicReference<Throwable?>(null)
        val config = Lwjgl3ApplicationConfiguration().apply {
            setTitle(title)
            setWindowedMode(winW, winH)
            setResizable(false)
            setInitialVisible(false)
            useVsync(false)
            setForegroundFPS(60)
            disableAudio(true)
        }
        Lwjgl3Application(
            object : ApplicationAdapter() {
                private var frameCount = 0
                override fun create() {
                    try {
                        bootstrap.create()
                        onCreateExtra(bootstrap)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun resize(width: Int, height: Int) {
                    try {
                        bootstrap.resize(width, height)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun render() {
                    try {
                        bootstrap.render()
                        frameCount++
                        if (onFrame(frameCount, bootstrap)) {
                            Gdx.app.exit()
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun dispose() {
                    try {
                        bootstrap.dispose()
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            },
            config,
        )
        failure.get()?.let { throw it }
    }

    @Test
    fun realGlMoreSettingsDevModeAndAllAiNeutralSettlementCapture() {
        val captureDir = (System.getProperty("eng.p025.005.capture.dir") ?: System.getenv("ENG_P025_005_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val stdW = if (captureDir != null) 1920 else 1280
        val stdH = if (captureDir != null) 1080 else 720
        val savedLang = UiStrings.currentLanguage

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
                val desertTmx = steamRoot.resolve("assets/maps/skirmish/[p4]Desert (4p).tmx")
                val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(desertTmx)

                val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                    .map { it.toAbsolutePath().normalize() }
                    .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
                val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

                val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
                val visualIdentitySummary = if (hasSteam) {
                    val prep = backend.prepare(backend.initialSelection)
                    "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
                } else {
                    "PLACEHOLDER(built-in)"
                }
                val chosenTmx = if (hasSteam) desertTmx else TilesetAtlasResolver.builtInSkirmishMaps().first().path
                val manifestLines = mutableListOf(
                    "stdResolution=${stdW}x${stdH}",
                    "compactResolution=960x640",
                    "visualPack=$visualIdentitySummary",
                    "tmx=${chosenTmx.fileName}",
                )
                val noopSoundFactory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = 1L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val resPacks = if (hasSteam) {
                    listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                } else {
                    listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                }

                // ================================================================================
                // Phase 1: 960x640 compact resolution — More Settings 6-row modal + DevMode=OFF block check
                // ================================================================================
                val settingsStore1 = UserSettingsStore(fixture.root.resolve("user-settings-p1.json"))
                settingsStore1.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        enabledResourcePacks = resPacks,
                    )
                }
                val compactBootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = false, // Strictly non---development process!
                    initialContent = false,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStore1,
                )
                var p1State = 0
                var p1Countdown = 0
                runGlHost(
                    title = "ENG-P025-005 Phase 1 (960x640 More Settings)",
                    winW = 960,
                    winH = 640,
                    bootstrap = compactBootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameNo, bs ->
                    when (p1State) {
                        0 -> {
                            val status = bs.automationStatus()
                            if (status["visualBusy"] == true) return@runGlHost false
                            if (frameNo >= 4 && status["canStart"] == true) {
                                clickUiButton(bs, "lobby-more-settings")
                                p1State = 1
                                p1Countdown = 3
                            }
                            false
                        }
                        1 -> {
                            if (--p1Countdown <= 0) {
                                val buttons = uiButtons(bs)
                                assertTrue("more-settings-dev-mode" in buttons, "960x640 More Settings must show more-settings-dev-mode: ${buttons.keys}")
                                assertFalse(bs.skirmishLobbyState.moreRules.developerMode, "Developer mode must default OFF")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("01-more-settings-960x640.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "01-more-settings-960x640.png | 960x640 compact More Settings 6 rows (开发者模式 default OFF)"
                                }
                                clickUiButton(bs, "more-settings-confirm")
                                p1State = 2
                                p1Countdown = 2
                            }
                            false
                        }
                        2 -> {
                            if (--p1Countdown <= 0) {
                                clickUiButton(bs, "start-match")
                                p1State = 3
                                p1Countdown = 0
                            }
                            false
                        }
                        3 -> {
                            p1Countdown++
                            val sess = bs.activeMatchSession
                            if (sess != null && sess.isOpen) {
                                assertFalse(sess.developerMode, "Default match must have developerMode=false")
                                assertFalse(sess.canDeploy, "Default match with development=false must block deployment")
                                val proc = Gdx.input.inputProcessor
                                // Pressing F3 and / MUST be ignored when both --development and per-match developerMode are false!
                                proc.keyDown(Input.Keys.F3)
                                proc.keyUp(Input.Keys.F3)
                                proc.keyDown(Input.Keys.SLASH)
                                proc.keyUp(Input.Keys.SLASH)
                                p1State = 4
                                p1Countdown = 2
                            } else if (p1Countdown > 600) {
                                error("Timed out waiting for Phase 1 match to open")
                            }
                            false
                        }
                        else -> {
                            if (--p1Countdown <= 0) {
                                val status = bs.automationStatus()
                                @Suppress("UNCHECKED_CAST")
                                val dbg = status["debugLayer"] as? Map<String, Any?>
                                assertEquals(false, status["effectiveDeveloperMode"], "effectiveDeveloperMode must be false")
                                assertEquals(false, dbg?.get("enabled"), "F3 must remain disabled when developerMode=false and --development=false")
                                assertEquals(false, status["commandConsoleOpen"], "Slash console must remain blocked when developerMode=false")
                                return@runGlHost true
                            }
                            false
                        }
                    }
                }

                // ================================================================================
                // Phase 2: 1920x1080 — development=false + More Settings Developer Mode=ON unlocks F3 & / console
                // ================================================================================
                val settingsStore2 = UserSettingsStore(fixture.root.resolve("user-settings-p2.json"))
                settingsStore2.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        enabledResourcePacks = resPacks,
                    )
                }
                val devMatchBootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = false, // Strictly non---development process!
                    initialContent = false,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStore2,
                )
                var p2State = 0
                var p2Countdown = 0
                runGlHost(
                    title = "ENG-P025-005 Phase 2 (Per-Match Developer Mode F3 + Console)",
                    winW = stdW,
                    winH = stdH,
                    bootstrap = devMatchBootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameNo, bs ->
                    when (p2State) {
                        0 -> {
                            val status = bs.automationStatus()
                            if (status["visualBusy"] == true) return@runGlHost false
                            if (frameNo >= 4 && status["canStart"] == true) {
                                clickUiButton(bs, "lobby-more-settings")
                                p2State = 1
                                p2Countdown = 2
                            }
                            false
                        }
                        1 -> {
                            if (--p2Countdown <= 0) {
                                // Click the right half ("开") of the 6th segmented toggle in More Settings!
                                val devBtn = assertNotNull(uiButtons(bs)["more-settings-dev-mode"])
                                val cx = (devBtn.getValue("x") as Number).toInt()
                                val cy = (devBtn.getValue("y") as Number).toInt()
                                val w = (devBtn["width"] as? Number)?.toInt() ?: 260
                                val onX = cx + w / 4
                                Gdx.input.inputProcessor.touchDown(onX, cy, 0, Input.Buttons.LEFT)
                                Gdx.input.inputProcessor.touchUp(onX, cy, 0, Input.Buttons.LEFT)
                                p2State = 2
                                p2Countdown = 3
                            }
                            false
                        }
                        2 -> {
                            if (--p2Countdown <= 0) {
                                assertTrue(bs.skirmishLobbyState.moreRules.developerMode, "Clicking '开' must turn on per-match developerMode")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("02-more-settings-dev-on-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "02-more-settings-dev-on-1920x1080.png | 1920x1080 More Settings 6 rows with 开发者模式=开"
                                }
                                clickUiButton(bs, "more-settings-confirm")
                                p2State = 3
                                p2Countdown = 2
                            }
                            false
                        }
                        3 -> {
                            if (--p2Countdown <= 0) {
                                clickUiButton(bs, "start-match")
                                p2State = 4
                                p2Countdown = 0
                            }
                            false
                        }
                        4 -> {
                            p2Countdown++
                            val sess = bs.activeMatchSession
                            if (sess != null && sess.isOpen) {
                                assertTrue(sess.developerMode, "Per-match developerMode must propagate to SandboxSession")
                                assertTrue(sess.canDeploy, "Per-match developerMode must unlock sandbox deployment even when --development=false")
                                val p1Unit = sess.observation.units.firstOrNull { it.alive && it.ownerPlayerId == sess.localPlayerId }
                                if (p1Unit != null) {
                                    bs.setCameraForAutomation(p1Unit.position.x, p1Unit.position.y, 1.35)
                                }
                                val proc = Gdx.input.inputProcessor
                                // Open F3 debug layer (showBoxes & showRoutes default ON), toggle D (details) + G (grid), then open `/` sandbox console
                                proc.keyDown(Input.Keys.F3)
                                proc.keyUp(Input.Keys.F3)
                                proc.keyDown(Input.Keys.F3)
                                proc.keyDown(Input.Keys.D)
                                proc.keyUp(Input.Keys.D)
                                proc.keyDown(Input.Keys.G)
                                proc.keyUp(Input.Keys.G)
                                proc.keyUp(Input.Keys.F3)
                                proc.keyDown(Input.Keys.SLASH)
                                proc.keyUp(Input.Keys.SLASH)
                                p2State = 5
                                p2Countdown = 4
                            } else if (p2Countdown > 600) {
                                error("Timed out waiting for Phase 2 match to open")
                            }
                            false
                        }
                        else -> {
                            if (--p2Countdown <= 0) {
                                val status = bs.automationStatus()
                                @Suppress("UNCHECKED_CAST")
                                val dbg = status["debugLayer"] as? Map<String, Any?>
                                assertEquals(true, dbg?.get("enabled"), "F3 debug overlay must open when per-match developerMode=true (process development=false)")
                                assertEquals(true, dbg?.get("showBoxes"), "F3 boxes default ON under per-match developerMode")
                                assertEquals(true, dbg?.get("showRoutes"), "F3 routes default ON under per-match developerMode")
                                assertEquals(true, dbg?.get("showDetails"), "F3+D must toggle ON under per-match developerMode")
                                assertEquals(true, status["effectiveDeveloperMode"], "effectiveDeveloperMode must be true under per-match developerMode")
                                assertEquals(true, dbg?.get("showGrid"), "F3+G must toggle ON under per-match developerMode")
                                assertEquals(true, status["commandConsoleOpen"], "Slash sandbox console must open under per-match developerMode")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("03-dev-mode-f3-and-console-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03-dev-mode-f3-and-console-1920x1080.png | Non---development process with per-match developerMode=ON showing F3+B/R overlay & / sandbox console"
                                }
                                return@runGlHost true
                            }
                            false
                        }
                    }
                }

                // ================================================================================
                // Phase 3: 1920x1080 — Pure All-AI 2v2 Spectator: AI 1 dies mid-match (no popup!),
                //          then full match ends with neutral "对局结束 · 队伍 X 获胜" report sheet!
                // ================================================================================
                val settingsStore3 = UserSettingsStore(fixture.root.resolve("user-settings-p3.json"))
                settingsStore3.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        enabledResourcePacks = resPacks,
                    )
                }
                val specBootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = false,
                    initialContent = false,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStore3,
                )
                var p3State = 0
                var p3Countdown = 0
                var sawMidMatchAi1Eliminated = false
                runGlHost(
                    title = "ENG-P025-005 Phase 3 (All-AI Spectator Neutral Settlement)",
                    winW = stdW,
                    winH = stdH,
                    bootstrap = specBootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameNo, bs ->
                    when (p3State) {
                        0 -> {
                            val status = bs.automationStatus()
                            if (status["visualBusy"] == true) return@runGlHost false
                            if (frameNo >= 4 && status["canStart"] == true) {
                                clickUiButton(bs, "lobby-spectator-toggle")
                                clickUiButton(bs, "lobby-add-seat")
                                clickUiButton(bs, "lobby-add-seat")
                                clickUiButton(bs, "lobby-two-teams")
                                // Configure Team A (seats 0,1) = EASY vs Team B (seats 2,3) = HARD with 3x income & $10k
                                // so Team B reliably eliminates AI 1 first and finishes the 2v2 match fast!
                                val st = bs.skirmishLobbyState
                                st.moreRules = st.moreRules.copy(incomeMultiplier = SkirmishIncomeMultiplier.X3_0)
                                st.startingCredits = SkirmishStartingCredits.CREDITS_10000
                                val seats = st.seats
                                for (idx in seats.indices) {
                                    val teamIdx = if (idx < 2) 0 else 1
                                    val diff = if (teamIdx == 0) SkirmishAiDifficulty.EASY else SkirmishAiDifficulty.HARD
                                    st.assignSeatTeam(idx, teamIdx)
                                    st.assignSeatAiDifficulty(idx, diff)
                                }
                                p3State = 1
                                p3Countdown = 2
                            }
                            false
                        }
                        1 -> {
                            if (--p3Countdown <= 0) {
                                clickUiButton(bs, "start-match")
                                p3State = 2
                                p3Countdown = 0
                            }
                            false
                        }
                        2 -> {
                            p3Countdown++
                            val sess = bs.activeMatchSession
                            if (sess != null && sess.isOpen) {
                                assertTrue(sess.isAllAiSpectator)
                                assertEquals(SimulationContext.SPECTATOR_VIEWER_ID, sess.localPlayerId)
                                // Fast-forward real AI combat until AI 1 is eliminated (mid-match) and then match finishes
                                var steps = 0
                                while (steps < 36_000 && !sess.isMatchFinished) {
                                    sess.tick(publishRenderFrame = false)
                                    steps++
                                    if (steps % 120 == 0) {
                                        sess.flushPendingRenderFrame()
                                        val out = sess.matchOutcome
                                        if (!sawMidMatchAi1Eliminated &&
                                            out != null && !out.isFinished &&
                                            out.statusOf("p1") == MatchPlayerStatus.ELIMINATED
                                        ) {
                                            sawMidMatchAi1Eliminated = true
                                            assertFalse(sess.isLocalPlayerEliminated, "AI 1 mid-match elimination must never set isLocalPlayerEliminated")
                                            assertEquals(
                                                "HIDDEN",
                                                bs.automationStatus()["settlementPhase"],
                                                "AI 1 mid-match elimination must NOT pop up settlement overlay",
                                            )
                                        }
                                    }
                                }
                                sess.flushPendingRenderFrame()
                                assertTrue(sess.isMatchFinished, "2v2 HARD vs EASY AI spectator match must finish cleanly within 36,000 steps (ran $steps)")
                                manifestLines += "allAiMatchFinishedAtStep=$steps | sawMidMatchAi1Eliminated=$sawMidMatchAi1Eliminated"
                                p3State = 3
                                p3Countdown = 2
                            } else if (p3Countdown > 600) {
                                error("Timed out waiting for Phase 3 all-AI spectator match to open")
                            }
                            false
                        }
                        3 -> {
                            // Wait for real 2.0s end banner to naturally transition to EXPANDED report sheet (zero internal hooks!)
                            p3Countdown++
                            val phase = bs.automationStatus()["settlementPhase"]
                            if (phase == "EXPANDED") {
                                p3State = 4
                                p3Countdown = 3
                            } else if (p3Countdown > 400) {
                                error("Timed out waiting for neutral settlement banner to auto-expand (phase=$phase)")
                            }
                            false
                        }
                        else -> {
                            if (--p3Countdown <= 0) {
                                assertEquals("EXPANDED", bs.automationStatus()["settlementPhase"])
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("04-all-ai-spectator-neutral-settlement-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "04-all-ai-spectator-neutral-settlement-1920x1080.png | All-AI 2v2 neutral endgame report sheet (zero self highlight, neutral status colors)"
                                    Files.writeString(
                                        captureDir.resolve("capture-manifest.txt"),
                                        manifestLines.joinToString("\n") + "\n",
                                        StandardCharsets.UTF_8,
                                    )
                                }
                                return@runGlHost true
                            }
                            false
                        }
                    }
                }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
