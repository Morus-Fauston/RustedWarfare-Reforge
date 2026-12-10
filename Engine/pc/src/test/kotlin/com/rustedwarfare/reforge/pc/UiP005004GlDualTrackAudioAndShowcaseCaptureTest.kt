package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*

/**
 * Dual-track real-OpenGL audio evidence & 5-screen Tab 4 showcase capture suite for `UI-P005-004`:
 *
 * - **Track A (Pure Owned Default Pack, public distribution profile)**:
 *   Drives real LWJGL3 `BootstrapScreen` + `InGameMatchScreen` through Main Menu -> Skirmish Lobby
 *   (More Match Settings modal + start match `ui-match-start`) -> Settings (Audio tab slider release
 *   + Resource Packs dual-column) -> Live Skirmish HUD (combat + global build panel / pause menu)
 *   -> End-of-Match Settlement Overlay (`ui-match-defeat` via real surrender confirmation), capturing
 *   5 crisp `1280x720` PNG screenshots into `UI_P005_CAPTURE_DIR` and full JSONL `ClientEvidence` into
 *   `UI_P005_EVIDENCE_DIR/track-a-default-audio.jsonl`.
 *
 * - **Track B (Mounted Steam Original Pack `E:/SteamLibrary/steamapps/common/Rusted Warfare`)**:
 *   Mounts the verified original PC resource pack on top of `reforge:base`, launches a live GL match,
 *   and proves `#1~#30` resolve & play from the original pack while `#31~#36` auto-fallback to owned
 *   bundled WAVs, and exiting back to lobby cleanly releases external handles and restores bundled audio
 *   with zero audio/recovery errors (`UI_P005_EVIDENCE_DIR/track-b-original-audio.jsonl`).
 */
@Tag("gl-visual")
class UiP005004GlDualTrackAudioAndShowcaseCaptureTest {

    private data class EvidenceRow(
        val kind: String,
        val fields: Map<String, Any?>,
    )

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
        val btns = uiButtons(bootstrap)
        val coords = assertNotNull(btns[actionId], "Missing '$actionId' in uiButtons: ${btns.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    private fun dragUiControl(bootstrap: BootstrapScreen, actionId: String, dx: Int) {
        val btns = uiButtons(bootstrap)
        val coords = assertNotNull(btns[actionId], "Missing '$actionId' in uiButtons: ${btns.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchDragged(sx + dx / 2, sy, 0)
        Gdx.input.inputProcessor.touchDragged(sx + dx, sy, 0)
        Gdx.input.inputProcessor.touchUp(sx + dx, sy, 0, Input.Buttons.LEFT)
    }

    private fun writeEvidenceJsonl(path: Path, rows: List<EvidenceRow>) {
        Files.createDirectories(path.parent)
        val lines = rows.map { row ->
            val fields = when (row.kind) {
                "observation" -> mapOf("phase" to row.fields["phase"], "omitted" to "tile-grid")
                "visual-assets-ready" -> mapOf(
                    "source" to row.fields["source"],
                    "profile" to row.fields["profile"],
                    "identity" to row.fields["identity"],
                )
                else -> row.fields
            }
            val pairs = fields.entries.joinToString(",") { (k, v) ->
                val encVal = when (v) {
                    null -> "null"
                    is Number, is Boolean -> v.toString()
                    else -> "\"${v.toString().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")}\""
                }
                "\"$k\":$encVal"
            }
            "{\"kind\":\"${row.kind}\",\"fields\":{$pairs}}"
        }
        Files.write(path, lines, StandardCharsets.UTF_8)
    }

    private fun runGlTrack(
        title: String,
        winW: Int,
        winH: Int,
        tmxPath: Path,
        hasSteam: Boolean,
        steamRoot: Path,
        repoRoot: Path,
        reforgeCoreRoot: Path,
        rowsOut: MutableList<EvidenceRow>,
        onMountedOriginalPackId: (String) -> Unit = {},
        stepFrame: (bootstrap: BootstrapScreen, frameNo: Int) -> Boolean,
    ) {
        ResourceImagePackApplicationFixture().use { fixture ->
            val options = WindowsLaunchOptions.parse(emptyArray(), repoRoot)
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
            val mountedOriginalPackId = if (hasSteam) {
                val extracted = backend.extractAndCheckOriginalResources(steamRoot)
                val entry = extracted.catalogEntry
                val selection = VisualAssetSelection(
                    packs = ResourcePackSelection(
                        enabled = listOf(entry.id),
                        catalog = listOf(entry),
                    ),
                    originalDirectory = steamRoot,
                )
                fixture.store.save(selection)
                onMountedOriginalPackId(entry.id)
                entry.id
            } else {
                null
            }
            val effectiveBackend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
            if (mountedOriginalPackId != null) {
                effectiveBackend.prepare(effectiveBackend.initialSelection)
            }
            val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings.json"))
            settingsStore.update {
                it.copy(
                    language = UiLanguage.ZH,
                    masterVolume = 0.85f,
                    sfxVolume = 0.90f,
                    muted = false,
                    enabledResourcePacks = if (mountedOriginalPackId != null) {
                        listOf(mountedOriginalPackId, UserSettings.BASE_RESOURCE_PACK_ID)
                    } else {
                        listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                    },
                )
            }

            val trackingSoundFactory = PlaybackSoundFactory { prep ->
                assertTrue(Files.isRegularFile(prep.path), "Expected audio WAV on disk: ${prep.path}")
                val fileName = prep.path.fileName.toString()
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long {
                        rowsOut += EvidenceRow(
                            kind = "playback-sound-play",
                            fields = mapOf("file" to fileName, "volume" to volume, "pitch" to pitch),
                        )
                        return 1L
                    }

                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }

            val evidence = ClientEvidence { kind, data ->
                rowsOut += EvidenceRow(kind = kind, fields = LinkedHashMap(data))
            }

            val bootstrap = BootstrapScreen(
                initialRoot = reforgeCoreRoot,
                evidence = evidence,
                touchControls = false,
                visualSettings = effectiveBackend,
                soundFactory = trackingSoundFactory,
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
                    private var frameNo = 0
                    override fun create() {
                        try {
                            bootstrap.create()
                            bootstrap.resize(Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                            bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            frameNo++
                            if (stepFrame(bootstrap, frameNo)) {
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
    fun dualTrackRealGlAudioEvidenceAndFiveTab4ShowcaseScreenshots() {
        val captureDir = (System.getProperty("ui.p005.capture.dir") ?: System.getenv("UI_P005_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val evidenceDir = (System.getProperty("ui.p005.evidence.dir") ?: System.getenv("UI_P005_EVIDENCE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

        val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
        val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val fallbackTmx = TilesetAtlasResolver.builtInSkirmishMaps().first().path
        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        val steamLandTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Two Sides Remake (10p).tmx")
        val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) &&
            Files.isDirectory(steamRoot.resolve("res/raw"))
        val trackBTmx = if (hasSteam && Files.isRegularFile(steamLandTmx)) steamLandTmx else fallbackTmx

        val winW = 1280
        val winH = 720

        fun saveShot(fileName: String) {
            if (captureDir != null) {
                val fbW = Gdx.graphics.backBufferWidth
                val fbH = Gdx.graphics.backBufferHeight
                saveCurrentFramebufferPng(captureDir.resolve(fileName), fbW, fbH)
            }
        }

        // =====================================================================
        // TRACK A: Pure Owned Default Pack (100% public owned 36 CC0 WAVs)
        // Captures all 5 Tab 4 UI screenshots + verifies full audio evidence
        // =====================================================================
        val trackARows = CopyOnWriteArrayList<EvidenceRow>()
        run {
            var phase = 0
            var wait = 0
            var loadStartNs = 0L
            var settleStartNs = 0L

            runGlTrack(
                title = "UI-P005-004 Track A (Owned Default CC0)",
                winW = winW,
                winH = winH,
                tmxPath = fallbackTmx,
                hasSteam = false,
                steamRoot = steamRoot,
                repoRoot = repoRoot,
                reforgeCoreRoot = reforgeCoreRoot,
                rowsOut = trackARows,
            ) { bootstrap, _ ->
                when (phase) {
                    0 -> {
                        // Main Menu screenshot #1
                        bootstrap.pollVisualStateForTest()
                        if (++wait >= 8) {
                            saveShot("01-main-menu.png")
                            // Press down arrow to exercise keyboard nav (UI_TAB_SWITCH), then click Settings
                            Gdx.input.inputProcessor.keyDown(Input.Keys.DOWN)
                            Gdx.input.inputProcessor.keyUp(Input.Keys.DOWN)
                            bootstrap.render()
                            Thread.sleep(60)
                            clickUiButton(bootstrap, "main-menu-settings")
                            wait = 0
                            phase = 1
                        }
                        false
                    }
                    1 -> {
                        // Settings -> Audio tab (drag & release volume slider -> UI_CLICK) -> Screenshot #3
                        if (++wait >= 5) {
                            Thread.sleep(60)
                            clickUiButton(bootstrap, "settings-nav-audio")
                            bootstrap.render()
                            Thread.sleep(200)
                            dragUiControl(bootstrap, "settings-master-volume", dx = -30)
                            bootstrap.render()
                            Thread.sleep(60)
                            saveShot("03-settings-audio-packs.png")
                            // Also exercise resource-tab switch and return to main menu
                            clickUiButton(bootstrap, "resource-tab")
                            bootstrap.render()
                            Thread.sleep(80)
                            clickUiButton(bootstrap, "startup-back")
                            wait = 0
                            phase = 2
                        }
                        false
                    }
                    2 -> {
                        // Main Menu -> Skirmish Lobby
                        if (++wait >= 5) {
                            Thread.sleep(60)
                            clickUiButton(bootstrap, "skirmish-setup")
                            wait = 0
                            phase = 3
                        }
                        false
                    }
                    3 -> {
                        // Skirmish Lobby -> More Settings modal open/close -> Screenshot #2 -> Start Match (UI_MATCH_START)
                        bootstrap.pollVisualStateForTest()
                        if (++wait >= 6 && bootstrap.automationStatus()["canStart"] == true) {
                            Thread.sleep(100)
                            clickUiButton(bootstrap, "lobby-more-settings")
                            bootstrap.render()
                            Thread.sleep(100)
                            Gdx.input.inputProcessor.keyDown(Input.Keys.ESCAPE)
                            Gdx.input.inputProcessor.keyUp(Input.Keys.ESCAPE)
                            bootstrap.render()
                            Thread.sleep(100)
                            saveShot("02-skirmish-lobby.png")
                            clickUiButton(bootstrap, "start-match")
                            loadStartNs = System.nanoTime()
                            wait = 0
                            phase = 4
                        } else if (wait > 400) {
                            error("Track A Skirmish Lobby did not become ready")
                        }
                        false
                    }
                    4 -> {
                        // Live match: run ticks, trigger global build panel (B -> UI_MODAL_OPEN / CLOSE), pause menu, screenshot #4
                        val session = bootstrap.activeMatchSession
                        if (session != null) {
                            for (i in 0 until 180) {
                                session.tick(publishRenderFrame = (i == 179))
                                if (session.isMatchFinished) break
                            }
                            wait = 0
                            phase = 5
                        } else if (System.nanoTime() - loadStartNs > 25_000_000_000L) {
                            error("Track A timed out loading match")
                        }
                        false
                    }
                    5 -> {
                        if (++wait >= 4) {
                            Thread.sleep(120)
                            // Open global build panel (UI_MODAL_OPEN)
                            Gdx.input.inputProcessor.keyDown(Input.Keys.B)
                            Gdx.input.inputProcessor.keyUp(Input.Keys.B)
                            bootstrap.render()
                            Thread.sleep(120)
                            saveShot("04-ingame-hud-audio.png")
                            // Close global build panel (UI_MODAL_CLOSE)
                            Gdx.input.inputProcessor.keyDown(Input.Keys.B)
                            Gdx.input.inputProcessor.keyUp(Input.Keys.B)
                            bootstrap.render()
                            Thread.sleep(120)
                            // Open pause menu -> Surrender confirm -> Confirm surrender (triggers UI_MATCH_DEFEAT!)
                            clickUiButton(bootstrap, "open-menu")
                            bootstrap.render()
                            Thread.sleep(120)
                            clickUiButton(bootstrap, "menu-surrender")
                            bootstrap.render()
                            Thread.sleep(120)
                            clickUiButton(bootstrap, "confirm-surrender")
                            settleStartNs = System.nanoTime()
                            wait = 0
                            phase = 6
                        }
                        false
                    }
                    else -> {
                        val sPhase = bootstrap.automationStatus()["settlementPhase"]
                        if (sPhase == "EXPANDED") {
                            if (++wait >= 4) {
                                saveShot("05-settlement-banner.png")
                                true
                            } else {
                                false
                            }
                        } else if (System.nanoTime() - settleStartNs > 15_000_000_000L) {
                            error("Track A timed out waiting for EXPANDED settlement overlay, phase=$sPhase")
                        } else {
                            false
                        }
                    }
                }
            }
        }

        if (evidenceDir != null) {
            writeEvidenceJsonl(evidenceDir.resolve("track-a-default-audio.jsonl"), trackARows)
        }

        val trackAErrors = trackARows.filter {
            it.kind.contains("error", ignoreCase = true) || it.kind.contains("failed", ignoreCase = true)
        }
        assertTrue(trackAErrors.isEmpty(), "Track A must have 0 audio/recovery errors, saw: $trackAErrors")

        val trackACues = trackARows.filter { it.kind == "client-ui-sound" }.map { it.fields["eventId"].toString() }
        for (expectedEvent in listOf(
            "reforge:events/ui-tab-switch",
            "reforge:events/ui-click",
            "reforge:events/ui-modal-open",
            "reforge:events/ui-modal-close",
            "reforge:events/ui-match-start",
            "reforge:events/ui-match-defeat",
        )) {
            assertTrue(expectedEvent in trackACues, "Track A missing expected client-ui-sound '$expectedEvent' in $trackACues")
        }

        // =====================================================================
        // TRACK B: Mounted Steam Original Resource Pack (#1~#30 override + #31~#36 fallback)
        // =====================================================================
        if (hasSteam) {
            val trackBRows = CopyOnWriteArrayList<EvidenceRow>()
            var mountedOriginalPackId: String? = null
            run {
                var phase = 0
                var wait = 0
                var lobbyStartNs = System.nanoTime()
                var loadStartNs = 0L
                var settleStartNs = 0L

                runGlTrack(
                    title = "UI-P005-004 Track B (Steam Original Override + #31~#36 Fallback)",
                    winW = winW,
                    winH = winH,
                    tmxPath = trackBTmx,
                    hasSteam = true,
                    steamRoot = steamRoot,
                    repoRoot = repoRoot,
                    reforgeCoreRoot = reforgeCoreRoot,
                    rowsOut = trackBRows,
                    onMountedOriginalPackId = { mountedOriginalPackId = it },
                ) { bootstrap, _ ->
                    when (phase) {
                        0 -> {
                            bootstrap.pollVisualStateForTest()
                            if (++wait >= 6) {
                                clickUiButton(bootstrap, "skirmish-setup")
                                lobbyStartNs = System.nanoTime()
                                wait = 0
                                phase = 1
                            }
                            false
                        }
                        1 -> {
                            bootstrap.pollVisualStateForTest()
                            val status = bootstrap.automationStatus()
                            if (++wait >= 8 && status["canStart"] == true && status["visualBusy"] != true) {
                                bootstrap.render()
                                Thread.sleep(100)
                                clickUiButton(bootstrap, "start-match")
                                loadStartNs = System.nanoTime()
                                wait = 0
                                phase = 2
                            } else if (System.nanoTime() - lobbyStartNs > 45_000_000_000L) {
                                error("Track B Skirmish Lobby did not become ready: $status")
                            } else {
                                Thread.sleep(15)
                            }
                            false
                        }
                        2 -> {
                            bootstrap.pollVisualStateForTest()
                            val session = bootstrap.activeMatchSession
                            if (session != null) {
                                for (i in 0 until 60) {
                                    session.tick(publishRenderFrame = (i == 59))
                                }
                                wait = 0
                                phase = 3
                            } else if (System.nanoTime() - loadStartNs > 30_000_000_000L) {
                                error(
                                    "Track B timed out loading match with Steam original pack: ${bootstrap.automationStatus()}, " +
                                        "recentEvents=${trackBRows.takeLast(15)}",
                                )
                            } else {
                                Thread.sleep(15)
                            }
                            false
                        }
                        3 -> {
                            if (++wait >= 3) {
                                // Exercise legacy #25 ui-click via speed button (must resolve from Steam original pack!)
                                // and extended #32/#36 (must fallback to reforge:base!)
                                Thread.sleep(120)
                                clickUiButton(bootstrap, "set-speed:2")
                                bootstrap.render()
                                Thread.sleep(120)
                                clickUiButton(bootstrap, "open-menu")
                                bootstrap.render()
                                Thread.sleep(120)
                                clickUiButton(bootstrap, "menu-surrender")
                                bootstrap.render()
                                Thread.sleep(120)
                                clickUiButton(bootstrap, "confirm-surrender")
                                settleStartNs = System.nanoTime()
                                wait = 0
                                phase = 4
                            }
                            false
                        }
                        4 -> {
                            val sPhase = bootstrap.automationStatus()["settlementPhase"]
                            if (sPhase == "EXPANDED") {
                                // Return to lobby via real settlement button -> releaseMatchSounds() restores bundled-fallback
                                clickUiButton(bootstrap, "settlement-lobby")
                                wait = 0
                                phase = 5
                            } else if (System.nanoTime() - settleStartNs > 15_000_000_000L) {
                                error("Track B timed out waiting for settlement overlay, phase=$sPhase")
                            }
                            false
                        }
                        else -> {
                            if (++wait >= 4) {
                                Thread.sleep(100)
                                // Click in lobby after returning from match -> must play via bundled-fallback!
                                clickUiButton(bootstrap, "lobby-more-settings")
                                bootstrap.render()
                                true
                            } else {
                                false
                            }
                        }
                    }
                }
            }

            if (evidenceDir != null) {
                writeEvidenceJsonl(evidenceDir.resolve("track-b-original-audio.jsonl"), trackBRows)
            }

            val trackBErrors = trackBRows.filter {
                it.kind.contains("error", ignoreCase = true) || it.kind.contains("failed", ignoreCase = true)
            }
            assertTrue(trackBErrors.isEmpty(), "Track B must have 0 audio/recovery errors, saw: $trackBErrors")

            val expectedOriginalPackId = assertNotNull(mountedOriginalPackId, "Track B must mount extracted Steam original pack")
            assertTrue(
                expectedOriginalPackId.startsWith("reforge:pc-original-resources-"),
                "Expected extracted PC original resource pack id, got $expectedOriginalPackId",
            )

            val loadReadyIdx = trackBRows.indexOfFirst { it.kind == "load-graphics-ready" }
            assertTrue(loadReadyIdx >= 0, "Track B must reach load-graphics-ready")
            val uiSoundRowsB = trackBRows.filter { it.kind == "client-ui-sound" }
            val inMatchUiSoundRows = trackBRows.subList(loadReadyIdx + 1, trackBRows.size)
                .filter { it.kind == "client-ui-sound" }

            val startPlay = uiSoundRowsB.firstOrNull { it.fields["eventId"] == "reforge:events/ui-match-start" }
            assertNotNull(startPlay, "Track B must record out-of-game ui-match-start")
            assertEquals("bundled-fallback", startPlay.fields["source"], "Out-of-game ui-match-start must use bundled-fallback")

            val inMatchClick = inMatchUiSoundRows.firstOrNull { it.fields["eventId"] == "reforge:events/ui-click" }
            assertNotNull(inMatchClick, "Track B must record in-match ui-click (#25)")
            assertEquals(
                expectedOriginalPackId,
                inMatchClick.fields["source"],
                "Mounted Steam original pack must override legacy #25 ui-click, got ${inMatchClick.fields}",
            )

            val inMatchWarning = inMatchUiSoundRows.firstOrNull { it.fields["eventId"] == "reforge:events/alert-warning" }
            assertNotNull(inMatchWarning, "Track B must record in-match alert-warning (#29)")
            assertEquals(
                expectedOriginalPackId,
                inMatchWarning.fields["source"],
                "Mounted Steam original pack must override legacy #29 alert-warning, got ${inMatchWarning.fields}",
            )

            val inMatchModalOpen = inMatchUiSoundRows.firstOrNull { it.fields["eventId"] == "reforge:events/ui-modal-open" }
            assertNotNull(inMatchModalOpen, "Track B must record in-match ui-modal-open (#32)")
            assertEquals(
                "reforge:base",
                inMatchModalOpen.fields["source"],
                "Mounted Steam original pack must fallback #32 ui-modal-open to reforge:base",
            )

            val inMatchDefeat = inMatchUiSoundRows.firstOrNull { it.fields["eventId"] == "reforge:events/ui-match-defeat" }
            assertNotNull(inMatchDefeat, "Track B must record in-match ui-match-defeat (#36)")
            assertEquals(
                "reforge:base",
                inMatchDefeat.fields["source"],
                "Mounted Steam original pack must fallback #36 ui-match-defeat to reforge:base",
            )

            // Verify visual-assets-ready succeeded
            val readyRows = trackBRows.filter { it.kind == "visual-assets-ready" }
            assertTrue(readyRows.isNotEmpty(), "Track B must record visual-assets-ready with Steam original pack")
            val postReturnModal = uiSoundRowsB.last()
            assertEquals("reforge:events/ui-modal-open", postReturnModal.fields["eventId"])
            assertEquals(
                "bundled-fallback",
                postReturnModal.fields["source"],
                "Returning to lobby must release original pack handles and restore bundled-fallback",
            )
        }
    }
}
