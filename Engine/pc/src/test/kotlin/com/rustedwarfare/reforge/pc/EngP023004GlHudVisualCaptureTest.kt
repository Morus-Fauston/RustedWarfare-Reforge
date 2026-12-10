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
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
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
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL verification & `1920×1080` screenshot capture for `ENG-P023-004`:
 * 1. Verifies full `BootstrapScreen` + `OutGameShellModule` + `InGameMatchScreen` (`ClientHostPort`)
 *    lifecycle in a real LWJGL3 OpenGL context with FreeType CJK fonts and steady-state HUD dirty gate
 *    (`hudLayoutRecomputes == 0`, `tooltipConstructions == 0`, `toFrontCalls == 0`, `outGameSyncs` unchanged
 *    across 60 steady-state frames).
 * 2. When `-Deng.p023.004.capture.dir` / `ENG_P023_004_CAPTURE_DIR` is set, captures 7 `1920×1080` PNGs:
 *    - `01-main-menu-dark.png` (Main Menu — DARK theme)
 *    - `02-main-menu-white.png` (Main Menu — WHITE theme)
 *    - `03-main-menu-bone.png` (Main Menu — BONE theme)
 *    - `04-skirmish-lobby.png` (Skirmish Lobby — multi-seat table & map preview)
 *    - `05-ingame-hud-zh-tooltip-groups-feed.png` (In-game HUD ZH — action bar, hovered structured Tooltip, control-group bar, message feed)
 *    - `06-ingame-hud-en-tooltip.png` (In-game HUD EN — hovered structured Tooltip & bilingual parity)
 *    - `07-post-match-settlement-8col.png` (Post-match 8-column settlement overlay)
 */
@Tag("gl-visual")
class EngP023004GlHudVisualCaptureTest {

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

    @Test
    fun realGlBootstrapHudDirtyGateAndVisualCaptures() {
        val captureDir = (System.getProperty("eng.p023.004.capture.dir") ?: System.getenv("ENG_P023_004_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720

        ResourceImagePackApplicationFixture().use { fixture ->
            val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
            val steamTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Two Sides Remake (10p).tmx")
            val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(steamTmx)

            val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                .map { it.toAbsolutePath().normalize() }
                .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
            val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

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

            val fallbackTmx = TilesetAtlasResolver.builtInSkirmishMaps().first().path
            val chosenTmx = if (hasSteam) steamTmx else fallbackTmx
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
                initialSkirmishMap = chosenTmx,
                userSettingsStore = settingsStore,
            )

            val failure = AtomicReference<Throwable?>(null)
            val savedLang = UiStrings.currentLanguage
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("ENG-P023-004 GL HUD & Theme Verification")
                setWindowedMode(winW, winH)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
            }

            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private var phase = 0
                    private var waitFrames = 0
                    private var loadStartedNanos = 0L
                    private var settlementStartedNanos = 0L
                    private val manifestLines = ArrayList<String>()

                    private fun captureIfEnabled(fileName: String, note: String) {
                        if (captureDir != null) {
                            val fbW = Gdx.graphics.backBufferWidth
                            val fbH = Gdx.graphics.backBufferHeight
                            val target = captureDir.resolve(fileName)
                            saveCurrentFramebufferPng(target, fbW, fbH)
                            manifestLines += "$fileName | ${fbW}x${fbH} | $note"
                        }
                    }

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
                            when (phase) {
                                // 0: Main Menu DARK
                                0 -> {
                                    if (++waitFrames >= 3) {
                                        captureIfEnabled("01-main-menu-dark.png", "Main Menu ZH DARK theme")
                                        bootstrap.setBuiltInTheme(BuiltInUiThemeId.WHITE, persist = false)
                                        waitFrames = 0
                                        phase = 1
                                    }
                                }
                                // 1: Main Menu WHITE
                                1 -> {
                                    if (++waitFrames >= 3) {
                                        captureIfEnabled("02-main-menu-white.png", "Main Menu ZH WHITE theme")
                                        bootstrap.setBuiltInTheme(BuiltInUiThemeId.BONE, persist = false)
                                        waitFrames = 0
                                        phase = 2
                                    }
                                }
                                // 2: Main Menu BONE -> navigate to Skirmish Lobby
                                2 -> {
                                    if (++waitFrames >= 3) {
                                        captureIfEnabled("03-main-menu-bone.png", "Main Menu ZH BONE theme")
                                        bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                                        bootstrap.appShell.popToOrPush(OutGameRoute.SKIRMISH_LOBBY)
                                        waitFrames = 0
                                        phase = 3
                                    }
                                }
                                // 3: Skirmish Lobby (DARK) -> verify lobby seat automation buttons & click Start Match
                                3 -> {
                                    bootstrap.pollVisualStateForTest()
                                    if (++waitFrames >= 8 && bootstrap.automationStatus()["canStart"] == true) {
                                        @Suppress("UNCHECKED_CAST")
                                        val lobbyBtnsBefore = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                        assertTrue("lobby-ffa" in lobbyBtnsBefore, "Expected lobby-ffa in uiButtons: ${lobbyBtnsBefore.keys}")
                                        assertTrue("lobby-two-teams" in lobbyBtnsBefore, "Expected lobby-two-teams in uiButtons: ${lobbyBtnsBefore.keys}")
                                        val initialAiCount = lobbyBtnsBefore.keys.count { it.startsWith("lobby-seat-") && it.endsWith("-ai") }
                                        assertTrue(initialAiCount >= 1, "Expected >= 1 AI seat in lobby uiButtons: ${lobbyBtnsBefore.keys}")
                                        val lastSeatNum = initialAiCount + 1
                                        clickUiButton(bootstrap, "lobby-seat-$lastSeatNum-remove")
                                        bootstrap.render()
                                        @Suppress("UNCHECKED_CAST")
                                        val afterRemoveBtns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                        assertEquals(initialAiCount - 1, afterRemoveBtns.keys.count { it.startsWith("lobby-seat-") && it.endsWith("-ai") })
                                        assertTrue("lobby-add-seat" in afterRemoveBtns, "Expected lobby-add-seat after removing AI seat")
                                        clickUiButton(bootstrap, "lobby-add-seat")
                                        bootstrap.render()
                                        @Suppress("UNCHECKED_CAST")
                                        val afterReAddBtns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                        assertEquals(initialAiCount, afterReAddBtns.keys.count { it.startsWith("lobby-seat-") && it.endsWith("-ai") })

                                        captureIfEnabled("04-skirmish-lobby.png", "Skirmish Lobby ZH DARK theme")
                                        clickUiButton(bootstrap, "start-match")
                                        loadStartedNanos = System.nanoTime()
                                        waitFrames = 0
                                        phase = 4
                                    } else if (waitFrames > 600) {
                                        error("Skirmish lobby never became ready to start: ${bootstrap.automationStatus()}")
                                    }
                                }
                                // 4: Poll match load until active session is ready
                                4 -> {
                                    if (bootstrap.activeMatchSession != null) {
                                        waitFrames = 0
                                        phase = 5
                                    } else if (System.nanoTime() - loadStartedNanos > 25_000_000_000L) {
                                        error("Timed out waiting for skirmish match session to load (status=${bootstrap.automationStatus()})")
                                    }
                                }
                                // 5: Populate battlefield, groups, queues, feed, verify 60 steady-state frames, then hover ZH Tooltip
                                5 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val p1 = session.localPlayerId
                                    val baseUnit = session.observation.units.first { it.alive && it.ownerPlayerId == p1 }
                                    val bx = baseUnit.position.x
                                    val by = baseUnit.position.y
                                    session.submitSandboxCommand("/credits $p1 +85000")
                                    val receipt = session.submitSandboxBatch(
                                        SandboxCommand.SpawnBatch(
                                            listOf(
                                                SandboxCommand.Deployment("lf1", SandboxCommand.Spawn("landFactory", Position(bx + 90.0, by), p1, 0.0)),
                                                SandboxCommand.Deployment("b1", SandboxCommand.Spawn("builder", Position(bx - 70.0, by + 50.0), p1, 0.0)),
                                                SandboxCommand.Deployment("b2", SandboxCommand.Spawn("builder", Position(bx - 70.0, by + 85.0), p1, 0.0)),
                                                SandboxCommand.Deployment("tk1", SandboxCommand.Spawn("c_tank", Position(bx - 120.0, by - 50.0), p1, 0.0)),
                                                SandboxCommand.Deployment("tk2", SandboxCommand.Spawn("c_tank", Position(bx - 90.0, by - 50.0), p1, 0.0)),
                                                SandboxCommand.Deployment("tk3", SandboxCommand.Spawn("c_tank", Position(bx - 60.0, by - 50.0), p1, 0.0)),
                                                SandboxCommand.Deployment("hl1", SandboxCommand.Spawn("c_helicopter", Position(bx + 20.0, by - 90.0), p1, 0.0)),
                                                SandboxCommand.Deployment("hl2", SandboxCommand.Spawn("c_helicopter", Position(bx + 60.0, by - 90.0), p1, 0.0)),
                                            ),
                                        ),
                                    )
                                    assertTrue(receipt.status == SandboxCommandStatus.APPLIED || receipt.status == SandboxCommandStatus.QUEUED)
                                    repeat(4) { session.tick(publishRenderFrame = true) }
                                    bootstrap.setCameraForAutomation(bx, by)

                                    // Save control groups 1 (tanks), 2 (helicopters), 3 (builders)
                                    session.selectBox(Position(bx - 140.0, by - 70.0), Position(bx - 40.0, by - 30.0))
                                    session.saveGroup(1)
                                    session.selectBox(Position(bx, by - 110.0), Position(bx + 80.0, by - 70.0))
                                    session.saveGroup(2)
                                    session.selectBox(Position(bx - 90.0, by + 30.0), Position(bx - 50.0, by + 105.0))
                                    session.saveGroup(3)

                                    // Select landFactory and queue production items (protruding count badges + progress)
                                    val lf = session.observation.units.first { it.ownerPlayerId == p1 && it.typeId == "landFactory" }
                                    session.select(lf.position)
                                    repeat(3) { session.produce("c_tank") }
                                    session.produce("builder")
                                    repeat(15) { session.tick(publishRenderFrame = true) }

                                    // Push realistic localized message feed entries with world jump coordinates
                                    bootstrap.pushMatchFeedEntry(
                                        bodyText = UiStrings.format("feed.buildingDone", "NAME" to session.localizedUnitTitle("landFactory", UiLanguage.ZH), language = UiLanguage.ZH),
                                        category = MatchFeedCategory.MILESTONE_BUILDING_DONE,
                                        worldJump = lf.position,
                                        language = UiLanguage.ZH,
                                    )
                                    bootstrap.pushMatchFeedEntry(
                                        bodyText = UiStrings.format("feed.unitProduced", "NAME" to session.localizedUnitTitle("c_tank", UiLanguage.ZH), language = UiLanguage.ZH) + " ×3",
                                        category = MatchFeedCategory.MILESTONE_UNIT_PRODUCED,
                                        worldJump = Position(bx - 90.0, by - 50.0),
                                        language = UiLanguage.ZH,
                                    )
                                    bootstrap.pushMatchFeedEntry(
                                        bodyText = UiStrings.get("feed.baseAttacked", UiLanguage.ZH),
                                        category = MatchFeedCategory.ALERT_BASE_UNDER_ATTACK,
                                        worldJump = Position(bx, by),
                                        isAlert = true,
                                        language = UiLanguage.ZH,
                                    )

                                    // Prime 1 frame after selection/group/feed setup, then assert 60 steady-state real-GL frames!
                                    bootstrap.render()
                                    bootstrap.resetHudPerfCounters()
                                    val syncBefore = bootstrap.hudPerfCounters().getValue("outGameSyncs")
                                    repeat(60) {
                                        session.tick(publishRenderFrame = true)
                                        bootstrap.render()
                                    }
                                    val counters = bootstrap.hudPerfCounters()
                                    assertEquals(syncBefore, counters.getValue("outGameSyncs"), "OutGameShellModule must skip syncs across steady-state frames")
                                    assertEquals(0L, counters.getValue("hudLayoutRecomputes"), "InGameHudOverlay.update() must run 0 times across steady-state frames")
                                    assertEquals(0L, counters.getValue("tooltipConstructions"), "Zero hover must construct 0 tooltips across 60 frames")
                                    assertEquals(0L, counters.getValue("toFrontCalls"), "toFront() must run 0 times across 60 frames")

                                    // Hover produce:c_tank button via real InputProcessor mouseMoved!
                                    @Suppress("UNCHECKED_CAST")
                                    val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                    val prodTankBtn = assertNotNull(uiButtons["produce:c_tank"], "Missing produce:c_tank in uiButtons: ${uiButtons.keys}")
                                    Gdx.input.inputProcessor.mouseMoved(prodTankBtn.getValue("x"), prodTankBtn.getValue("y"))
                                    waitFrames = 0
                                    phase = 6
                                }
                                // 6: Capture ZH In-Game HUD + Hovered Tooltip + Groups + Feed, then switch to EN builder hover
                                6 -> {
                                    if (++waitFrames >= 2) {
                                        assertTrue(bootstrap.hudPerfCounters().getValue("tooltipConstructions") >= 1L, "Expected hovered tooltip to construct lazily")
                                        captureIfEnabled(
                                            "05-ingame-hud-zh-tooltip-groups-feed.png",
                                            "In-Game HUD ZH (action bar, hovered produce:c_tank Tooltip, control groups 1..3, message feed, queue badges)",
                                        )
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        bootstrap.setLanguage(UiLanguage.EN, persist = false)
                                        val builder = session.observation.units.first { it.ownerPlayerId == session.localPlayerId && it.typeId == "builder" }
                                        session.select(builder.position)
                                        bootstrap.render()
                                        @Suppress("UNCHECKED_CAST")
                                        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
                                        val buildBtn = uiButtons["choose-construction:c_turret_t1"]
                                            ?: uiButtons.entries.firstOrNull { it.key.startsWith("choose-construction:") }?.value
                                        val resolvedBuildBtn = assertNotNull(buildBtn, "Missing choose-construction button: ${uiButtons.keys}")
                                        Gdx.input.inputProcessor.mouseMoved(resolvedBuildBtn.getValue("x"), resolvedBuildBtn.getValue("y"))
                                        waitFrames = 0
                                        phase = 7
                                    }
                                }
                                // 7: Capture EN In-Game HUD + Hovered Construction Tooltip, then open menu & surrender via UI buttons!
                                7 -> {
                                    if (++waitFrames >= 2) {
                                        captureIfEnabled(
                                            "06-ingame-hud-en-tooltip.png",
                                            "In-Game HUD EN (builder common commands, hovered c_turret_t1 structured Tooltip, EN group bar & feed)",
                                        )
                                        bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                                        Gdx.input.inputProcessor.mouseMoved(20, 20)
                                        bootstrap.render()
                                        clickUiButton(bootstrap, "open-menu")
                                        bootstrap.render()
                                        clickUiButton(bootstrap, "menu-surrender")
                                        bootstrap.render()
                                        clickUiButton(bootstrap, "confirm-surrender")
                                        settlementStartedNanos = System.nanoTime()
                                        waitFrames = 0
                                        phase = 8
                                    }
                                }
                                // 8: Wait for BANNER -> EXPANDED transition & capture 8-Column Post-Match Settlement Overlay
                                8 -> {
                                    val sPhase = bootstrap.automationStatus()["settlementPhase"]
                                    if (sPhase == "EXPANDED") {
                                        if (++waitFrames >= 2) {
                                            captureIfEnabled(
                                                "07-post-match-settlement-8col.png",
                                                "Post-Match 8-Column Settlement Overlay ZH (Player, Team, Status, Produced, Built, Killed, Lost, Income + Total)",
                                            )
                                            if (captureDir != null) {
                                                val manifest = buildString {
                                                    appendLine("ticket=ENG-P023-004")
                                                    appendLine("visualAssets=$visualIdentitySummary")
                                                    appendLine("map=${chosenTmx.fileName}")
                                                    appendLine("contentPack=reforge:core")
                                                    manifestLines.forEach(::appendLine)
                                                }
                                                Files.writeString(captureDir.resolve("capture-manifest.txt"), manifest, StandardCharsets.UTF_8)
                                            }
                                            Gdx.app.exit()
                                            phase = 9
                                        }
                                    } else if (System.nanoTime() - settlementStartedNanos > 12_000_000_000L) {
                                        error("Timed out waiting for EXPANDED settlementPhase, stuck at $sPhase")
                                    }
                                }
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
}
