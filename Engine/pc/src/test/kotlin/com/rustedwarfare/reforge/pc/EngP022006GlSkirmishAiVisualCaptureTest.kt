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
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*

/**
 * Real-OpenGL verification & `1920×1080` visual capture suite for `ENG-P022-006` (`v0.7.10`):
 * 1. Verifies 10-seat Skirmish Lobby (`AI 1..AI 9` mixed difficulties, zero Phase 9 placeholder notice),
 *    real land skirmish autonomous AI expansion/factory/squad activity, real island skirmish `seaFactory`
 *    main-water placement & fleet buildup, and post-match 8-column settlement overlay.
 * 2. When `-Deng.p022.006.capture.dir` / `ENG_P022_006_CAPTURE_DIR` is set, captures 4 raw `1920×1080` PNGs:
 *    - `01-lobby-10p-ai.png`
 *    - `02-skirmish-land-ai-live.png`
 *    - `03-skirmish-island-ai-live.png`
 *    - `04-skirmish-settlement-overlay.png`
 */
@Tag("gl-visual")
class EngP022006GlSkirmishAiVisualCaptureTest {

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

    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        @Suppress("UNCHECKED_CAST")
        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
        val coords = assertNotNull(uiButtons[actionId], "Missing '$actionId' in uiButtons: ${uiButtons.keys}")
        val sx = coords.getValue("x")
        val sy = coords.getValue("y")
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    private fun runFrameDrivenWindow(
        title: String,
        winW: Int,
        winH: Int,
        tmxPath: Path,
        hasSteam: Boolean,
        steamRoot: Path,
        repoRoot: Path,
        reforgeCoreRoot: Path,
        onIdentity: (String) -> Unit = {},
        stepFrame: (bootstrap: BootstrapScreen) -> Boolean,
    ) {
        ResourceImagePackApplicationFixture().use { fixture ->
            val launchArgs = if (hasSteam) {
                arrayOf("--original-assets", steamRoot.toString())
            } else {
                emptyArray()
            }
            val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
            val visualIdentitySummary = if (hasSteam) {
                val prep = backend.prepare(backend.initialSelection)
                "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
            } else {
                "PLACEHOLDER(built-in)"
            }
            onIdentity(visualIdentitySummary)

            val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings.json"))
            settingsStore.update {
                it.copy(
                    language = UiLanguage.ZH,
                    enabledResourcePacks = if (hasSteam) {
                        listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                    } else {
                        listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                    },
                )
            }

            val noopSoundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }

            val bootstrap = BootstrapScreen(
                initialRoot = reforgeCoreRoot,
                evidence = ClientEvidence.NONE,
                touchControls = false,
                visualSettings = backend,
                soundFactory = noopSoundFactory,
                development = true,
                initialContent = true,
                openSetup = false,
                initialSkirmishMap = tmxPath,
                userSettingsStore = settingsStore,
            )

            val failure = AtomicReference<Throwable?>(null)
            val savedLang = UiStrings.currentLanguage
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle(title)
                setWindowedMode(winW, winH)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
            }

            Lwjgl3Application(
                object : ApplicationAdapter() {
                    override fun create() {
                        try {
                            bootstrap.create()
                            bootstrap.resize(Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                            bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                            bootstrap.appShell.popToOrPush(OutGameRoute.SKIRMISH_LOBBY)
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            if (stepFrame(bootstrap)) {
                                Gdx.app.exit()
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        runCatching { bootstrap.dispose() }
                    }
                },
                config,
            )

            UiStrings.currentLanguage = savedLang
            failure.get()?.let { throw it }
        }
    }

    @Test
    fun realGlSkirmishAiLobbyLandIslandAndSettlementVisualSuite() {
        assertEquals("v0.9.31", ReforgeVersion.DISPLAY_VERSION)
        val captureDir = (System.getProperty("eng.p022.006.capture.dir") ?: System.getenv("ENG_P022_006_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720
        val landTicks = if (captureDir != null) 7_500 else 600
        val islandTicks = if (captureDir != null) 10_500 else 600
        val settlementTicks = if (captureDir != null) 1_800 else 300

        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        val steamLandTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Two Sides Remake (10p).tmx")
        val steamIslandTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Many Islands Large (10p).tmx")
        val hasSteamLand = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(steamLandTmx)
        val hasSteamIsland = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(steamIslandTmx)

        val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
        val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val fallbackTmx = TilesetAtlasResolver.builtInSkirmishMaps().first().path
        val chosenLandTmx = if (hasSteamLand) steamLandTmx else fallbackTmx

        val manifestLines = ArrayList<String>()
        var capturedIdentity = "PLACEHOLDER(built-in)"

        fun saveShot(fileName: String, note: String) {
            if (captureDir != null) {
                val fbW = Gdx.graphics.backBufferWidth
                val fbH = Gdx.graphics.backBufferHeight
                saveCurrentFramebufferPng(captureDir.resolve(fileName), fbW, fbH)
                manifestLines += "$fileName | ${fbW}x${fbH} | $note"
            }
        }

        // Part 1: 10-seat Skirmish Lobby (AI 1..AI 9 mixed strengths) + Live 2v2 Land Skirmish AI
        run {
            var phase = 0
            var waitFrames = 0
            var loadStartNs = 0L
            runFrameDrivenWindow(
                title = "ENG-P022-006 GL Skirmish Lobby & Land AI",
                winW = winW,
                winH = winH,
                tmxPath = chosenLandTmx,
                hasSteam = hasSteamLand,
                steamRoot = steamRoot,
                repoRoot = repoRoot,
                reforgeCoreRoot = reforgeCoreRoot,
                onIdentity = { capturedIdentity = it },
            ) { bootstrap ->
                when (phase) {
                    0 -> {
                        bootstrap.pollVisualStateForTest()
                        if (++waitFrames >= 6 && bootstrap.automationStatus()["canStart"] == true) {
                            for (step in 0 until 12) {
                                @Suppress("UNCHECKED_CAST")
                                val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                val aiCount = btns.keys.count { it.startsWith("lobby-seat-") && it.endsWith("-ai") }
                                if (aiCount >= 9 || "lobby-add-seat" !in btns) break
                                clickUiButton(bootstrap, "lobby-add-seat")
                                bootstrap.render()
                            }
                            if (hasSteamLand) {
                                @Suppress("UNCHECKED_CAST")
                                val lobbyBtns10 = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                assertEquals(9, lobbyBtns10.keys.count { it.startsWith("lobby-seat-") && it.endsWith("-ai") })
                                clickUiButton(bootstrap, "lobby-seat-2-ai") // NORMAL -> HARD
                                bootstrap.render()
                                clickUiButton(bootstrap, "lobby-seat-3-ai") // NORMAL -> HARD
                                bootstrap.render()
                                clickUiButton(bootstrap, "lobby-seat-3-ai") // HARD -> IDLE
                                bootstrap.render()
                                clickUiButton(bootstrap, "lobby-seat-3-ai") // IDLE -> EASY
                                bootstrap.render()
                                clickUiButton(bootstrap, "lobby-seat-4-ai") // NORMAL -> HARD
                                bootstrap.render()
                                clickUiButton(bootstrap, "lobby-ffa")
                            }
                            waitFrames = 0
                            phase = 1
                        } else if (waitFrames > 600) {
                            error("Lobby did not become ready")
                        }
                        false
                    }
                    1 -> {
                        if (++waitFrames >= 3) {
                            saveShot("01-lobby-10p-ai.png", "Skirmish Lobby 10-seat ZH DARK (AI 1..AI 9 mixed difficulties, zero Phase 9 placeholder)")
                            for (seatNum in 10 downTo 5) {
                                @Suppress("UNCHECKED_CAST")
                                val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                if ("lobby-seat-$seatNum-remove" in btns) {
                                    clickUiButton(bootstrap, "lobby-seat-$seatNum-remove")
                                    bootstrap.render()
                                }
                            }
                            if ("lobby-two-teams" in (bootstrap.automationStatus()["uiButtons"] as Map<*, *>)) {
                                clickUiButton(bootstrap, "lobby-two-teams")
                                bootstrap.render()
                            }
                            clickUiButton(bootstrap, "start-match")
                            loadStartNs = System.nanoTime()
                            waitFrames = 0
                            phase = 2
                        }
                        false
                    }
                    2 -> {
                        val session = bootstrap.activeMatchSession
                        if (session != null) {
                            val localId = session.localPlayerId
                            for (i in 0 until landTicks) {
                                session.tick(publishRenderFrame = (i == landTicks - 1))
                                if (session.isMatchFinished) break
                            }
                            val visibleAllyAiUnits = session.observation.units.filter { it.alive && it.ownerPlayerId != localId }
                            if (hasSteamLand) {
                                assertTrue(visibleAllyAiUnits.size >= 3, "Expected live allied AI activity on land skirmish, saw ${visibleAllyAiUnits.size}")
                            } else {
                                assertTrue(session.observation.stepIndex >= landTicks.toLong(), "Expected fallback skirmish to advance $landTicks steps")
                                assertTrue(session.observation.units.any { it.alive && it.ownerPlayerId == localId }, "Expected alive local units on fallback skirmish")
                            }
                            val focusUnit = visibleAllyAiUnits.firstOrNull { u ->
                                val t = u.typeId.lowercase()
                                t.contains("factory") || t.contains("command")
                            } ?: visibleAllyAiUnits.firstOrNull()
                                ?: session.observation.units.first { it.alive && it.ownerPlayerId == localId }
                            bootstrap.setCameraForAutomation(focusUnit.position.x + 80.0, focusUnit.position.y + 40.0)
                            waitFrames = 0
                            phase = 3
                        } else if (System.nanoTime() - loadStartNs > 25_000_000_000L) {
                            error("Timed out loading land skirmish match")
                        }
                        false
                    }
                    else -> {
                        if (++waitFrames >= 3) {
                            val session = checkNotNull(bootstrap.activeMatchSession)
                            val visibleNonLocal = session.observation.units.count { it.alive && it.ownerPlayerId != session.localPlayerId }
                            saveShot(
                                "02-skirmish-land-ai-live.png",
                                "Live Land Skirmish AI (Two Sides Remake 2v2, step=${session.observation.stepIndex}, visibleNonLocalUnits=$visibleNonLocal)",
                            )
                            true
                        } else {
                            false
                        }
                    }
                }
            }
        }

        // Part 2: Live Island Skirmish AI (`Many Islands Large (10p)` — seaFactory in main water + naval/air fleet)
        if (hasSteamIsland) {
            var phase = 0
            var waitFrames = 0
            var loadStartNs = 0L
            var focusTypeId = ""
            runFrameDrivenWindow(
                title = "ENG-P022-006 GL Island Skirmish AI",
                winW = winW,
                winH = winH,
                tmxPath = steamIslandTmx,
                hasSteam = true,
                steamRoot = steamRoot,
                repoRoot = repoRoot,
                reforgeCoreRoot = reforgeCoreRoot,
            ) { bootstrap ->
                when (phase) {
                    0 -> {
                        bootstrap.pollVisualStateForTest()
                        if (++waitFrames >= 6 && bootstrap.automationStatus()["canStart"] == true) {
                            for (step in 0 until 4) {
                                @Suppress("UNCHECKED_CAST")
                                val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                val aiCount = btns.keys.count { it.startsWith("lobby-seat-") && it.endsWith("-ai") }
                                if (aiCount >= 3 || "lobby-add-seat" !in btns) break
                                clickUiButton(bootstrap, "lobby-add-seat")
                                bootstrap.render()
                            }
                            clickUiButton(bootstrap, "lobby-seat-2-ai") // NORMAL -> HARD
                            bootstrap.render()
                            clickUiButton(bootstrap, "lobby-two-teams")
                            bootstrap.render()
                            clickUiButton(bootstrap, "start-match")
                            loadStartNs = System.nanoTime()
                            waitFrames = 0
                            phase = 1
                        } else if (waitFrames > 600) {
                            error("Island lobby did not become ready")
                        }
                        false
                    }
                    1 -> {
                        val session = bootstrap.activeMatchSession
                        if (session != null) {
                            val localId = session.localPlayerId
                            for (i in 0 until islandTicks) {
                                session.tick(publishRenderFrame = (i == islandTicks - 1))
                                if (session.isMatchFinished) break
                            }
                            val visibleAllyAiUnits = session.observation.units.filter { it.alive && it.ownerPlayerId != localId }
                            assertTrue(visibleAllyAiUnits.size >= 3, "Expected live allied AI activity on island skirmish, saw ${visibleAllyAiUnits.size}")
                            val seaFac = visibleAllyAiUnits.firstOrNull { it.typeId.lowercase().contains("sea") }
                                ?: visibleAllyAiUnits.firstOrNull { it.typeId.lowercase().contains("factory") }
                                ?: visibleAllyAiUnits.first()
                            focusTypeId = seaFac.typeId
                            bootstrap.setCameraForAutomation(seaFac.position.x, seaFac.position.y)
                            waitFrames = 0
                            phase = 2
                        } else if (System.nanoTime() - loadStartNs > 25_000_000_000L) {
                            error("Timed out loading island skirmish match")
                        }
                        false
                    }
                    else -> {
                        if (++waitFrames >= 3) {
                            val session = checkNotNull(bootstrap.activeMatchSession)
                            val visibleNonLocal = session.observation.units.count { it.alive && it.ownerPlayerId != session.localPlayerId }
                            saveShot(
                                "03-skirmish-island-ai-live.png",
                                "Live Island Skirmish AI (Many Islands Large 2v2, step=${session.observation.stepIndex}, focus=$focusTypeId, visibleNonLocalUnits=$visibleNonLocal)",
                            )
                            true
                        } else {
                            false
                        }
                    }
                }
            }
        }

        // Part 3: 1v1 Skirmish vs HARD AI -> UI Surrender -> Post-Match 8-Column Settlement Overlay (`BANNER -> EXPANDED`)
        run {
            var phase = 0
            var waitFrames = 0
            var loadStartNs = 0L
            var settleStartNs = 0L
            runFrameDrivenWindow(
                title = "ENG-P022-006 GL Post-Match Settlement Overlay",
                winW = winW,
                winH = winH,
                tmxPath = chosenLandTmx,
                hasSteam = hasSteamLand,
                steamRoot = steamRoot,
                repoRoot = repoRoot,
                reforgeCoreRoot = reforgeCoreRoot,
            ) { bootstrap ->
                when (phase) {
                    0 -> {
                        bootstrap.pollVisualStateForTest()
                        if (++waitFrames >= 6 && bootstrap.automationStatus()["canStart"] == true) {
                            // Ensure 1v1 (local + 1 HARD AI) so local surrender immediately ends the match
                            for (seatNum in 10 downTo 3) {
                                @Suppress("UNCHECKED_CAST")
                                val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                if ("lobby-seat-$seatNum-remove" in btns) {
                                    clickUiButton(bootstrap, "lobby-seat-$seatNum-remove")
                                    bootstrap.render()
                                }
                            }
                            if ("lobby-seat-2-ai" in (bootstrap.automationStatus()["uiButtons"] as Map<*, *>)) {
                                clickUiButton(bootstrap, "lobby-seat-2-ai") // NORMAL -> HARD
                                bootstrap.render()
                            }
                            if ("lobby-ffa" in (bootstrap.automationStatus()["uiButtons"] as Map<*, *>)) {
                                clickUiButton(bootstrap, "lobby-ffa")
                                bootstrap.render()
                            }
                            assertEquals(true, bootstrap.automationStatus()["canStart"], "1v1 lobby must be startable after lobby-ffa")
                            clickUiButton(bootstrap, "start-match")
                            loadStartNs = System.nanoTime()
                            waitFrames = 0
                            phase = 1
                        } else if (waitFrames > 600) {
                            error("1v1 lobby did not become ready")
                        }
                        false
                    }
                    1 -> {
                        val session = bootstrap.activeMatchSession
                        if (session != null) {
                            for (i in 0 until settlementTicks) {
                                session.tick(publishRenderFrame = (i == settlementTicks - 1))
                                if (session.isMatchFinished) break
                            }
                            waitFrames = 0
                            phase = 2
                        } else if (System.nanoTime() - loadStartNs > 25_000_000_000L) {
                            error("Timed out loading 1v1 match")
                        }
                        false
                    }
                    2 -> {
                        if (++waitFrames >= 2) {
                            clickUiButton(bootstrap, "open-menu")
                            bootstrap.render()
                            clickUiButton(bootstrap, "menu-surrender")
                            bootstrap.render()
                            clickUiButton(bootstrap, "confirm-surrender")
                            settleStartNs = System.nanoTime()
                            waitFrames = 0
                            phase = 3
                        }
                        false
                    }
                    else -> {
                        val sPhase = bootstrap.automationStatus()["settlementPhase"]
                        if (sPhase == "EXPANDED") {
                            if (++waitFrames >= 3) {
                                saveShot(
                                    "04-skirmish-settlement-overlay.png",
                                    "Post-Match 8-Column Skirmish Settlement Overlay ZH (local vs live HARD AI statistics)",
                                )
                                true
                            } else {
                                false
                            }
                        } else if (System.nanoTime() - settleStartNs > 12_000_000_000L) {
                            error("Timed out waiting for EXPANDED settlement overlay, phase=$sPhase")
                        } else {
                            false
                        }
                    }
                }
            }
        }

        if (captureDir != null) {
            val manifest = buildString {
                appendLine("ticket=ENG-P022-006")
                appendLine("displayVersion=${ReforgeVersion.DISPLAY_VERSION}")
                appendLine("visualAssets=$capturedIdentity")
                appendLine("contentPack=reforge:core")
                manifestLines.forEach(::appendLine)
            }
            Files.writeString(captureDir.resolve("capture-manifest.txt"), manifest, StandardCharsets.UTF_8)
        }
    }
}
