package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.SettlementOverlayPhase
import com.rustedwarfare.reforge.client.hud.SettlementReportTab
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.seekReplayTo
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.*
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("gl-visual")
class EngP041002TimelineChartVisualCaptureTest {
    private fun repoRoot(): Path = sequenceOf(Paths.get(""), Paths.get(".."), Paths.get("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first {
            Files.isRegularFile(
                it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
            )
        }

    private fun savePng(target: Path, width: Int, height: Int) {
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

    private fun buildRichTimelineReplay(pack: ContentPackChoice): ReplayTape {
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.content.units))
            .copy(
                unitDefinitions = pack.content.units,
                matchRulesContract = MatchRulesContract(winMode = MatchWinMode.ELIMINATION, incomeMultiplier = 1.5f),
            )
        val scene = base.copy(
            scenarioId = "p041-002-visual",
            economyContract = EconomyContract(base.players.associate { it.playerId to 3500L }),
        )
        val p1 = scene.players[0].playerId
        val p2 = scene.players[1].playerId
        val p3 = scene.players.getOrNull(2)?.playerId ?: p2
        val p2Unit = scene.units.firstOrNull { it.ownerPlayerId == p2 }?.unitId
        val p3Unit = scene.units.firstOrNull { it.ownerPlayerId == p3 }?.unitId
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, "map:timeline_demo.map")
        return OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 2042L)
            var seq = 1L
            val w = host.context.world
            for (s in 0L..1200L) {
                if (s == 350L) {
                    host.submit(SandboxCommandRequest(seq++, w, host.generation, "/credits $p1 +1400"))
                    if (p3Unit != null) {
                        host.submit(SandboxCommandRequest(seq++, w, host.generation, "/damage $p3Unit 99999 source=$p1"))
                    }
                }
                if (s == 650L) {
                    host.submit(SandboxCommandRequest(seq++, w, host.generation, "/credits $p2 +900"))
                    if (p2Unit != null) {
                        host.submit(SandboxCommandRequest(seq++, w, host.generation, "/damage $p2Unit 99999 source=$p1"))
                    }
                }
                if (s == 700L && p3 != p2) {
                    host.context.submit(SurrenderAction("surr-$p3", p3, w))
                }
                if (s == 1050L) {
                    host.submit(SandboxCommandRequest(seq++, w, host.generation, "/credits $p1 +1800"))
                }
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot().withEmbeddedScenario(scene)
        }
    }

    @Test
    fun capturesSettlementTimelineTabsAndReplayFloatingOverlay() {
        val root = repoRoot()
        val captureDir = System.getenv("RTS_P041_002_CAPTURE_DIR")?.let { Paths.get(it) }
            ?: Files.createTempDirectory("p041-002-visual-")
        val source = System.getenv("RTS_ORIGINAL_ASSETS")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val savedLang = UiStrings.currentLanguage
        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        inputControlMode = InputControlMode.FORCE_DESKTOP,
                        touchPresetChosen = true,
                        enabledResourcePacks = listOfNotNull(
                            source?.let { VisualAssetSource.ORIGINAL.resourcePackId },
                            UserSettings.BASE_RESOURCE_PACK_ID,
                        ),
                    )
                }
                val sounds = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float) = 0L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val diagDir = fixture.root.resolve("diagnostics")
                val screen = BootstrapScreen(
                    initialRoot = core,
                    touchControls = false,
                    visualSettings = settings,
                    soundFactory = sounds,
                    development = false,
                    initialContent = false,
                    openSetup = false,
                    userSettingsStore = store,
                    diagnosticsDirectory = diagDir,
                )
                val failure = AtomicReference<Throwable?>(null)
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("ENG-P041-002 Visual Gate")
                    setWindowedMode(1280, 720)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(false)
                    disableAudio(true)
                }
                val app = object : ApplicationAdapter() {
                    var phase = 0
                    var frames = 0
                    lateinit var replayPath: Path

                    override fun create() {
                        screen.create()
                        UiStrings.currentLanguage = UiLanguage.ZH
                    }

                    override fun resize(width: Int, height: Int) = screen.resize(width, height)

                    private fun shot(name: String) {
                        repeat(3) { screen.render() }
                        savePng(captureDir.resolve("$name.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                    }

                    override fun render() {
                        try {
                            screen.render()
                            check(++frames < 2400) { "Timeout in phase=$phase err=${screen.launchCoordinator.loadError}" }
                            if (screen.launchCoordinator.loading) {
                                Thread.sleep(8)
                                return
                            }
                            when (phase) {
                                0 -> {
                                    if (frames < 4) return
                                    val pack = com.rustedwarfare.reforge.client.save.builtInSavePack()
                                    val tape = buildRichTimelineReplay(pack)
                                    replayPath = screen.replayControls.archive().storeDirect(tape)

                                    // Launch live skirmish with 3 seats so we can produce real 300-step samples + elimination in Settlement!
                                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                    val lobby = screen.skirmishLobbyScreen
                                    val entry = OutGameMapCatalog.entries().first { it.maxPlayers >= 2 }
                                    screen.launchCoordinator.lobbyExplicitMapChosen = true
                                    lobby.applySelectedMap(entry)
                                    screen.launchCoordinator.launchFromSkirmishLobby(lobby.lobbyState.buildLaunchConfig().copy(randomSeed = 77L))
                                    phase = 1
                                }
                                1 -> {
                                    val live = screen.activeMatchSession ?: return
                                    // Advance 920 steps (0, 300, 600, 900 + finish at 920) then surrender to trigger full settlement!
                                    repeat(920) { live.tick() }
                                    check(live.surrender() is ActionResult.Accepted)
                                    repeat(5) { if (!live.isMatchFinished) live.tick() }
                                    // Let one frame observe match end so matchFinishedTriggered latches before skipping banner!
                                    screen.render()
                                    screen.inGameScreen.settlementOverlay.skipBannerToExpanded()
                                    screen.inGameScreen.settlementOverlay.selectReportTab(SettlementReportTab.TIMELINE)
                                    screen.inGameScreen.settlementOverlay.timelineChartPanel.selectMetric(MatchTimelineMetric.TOTAL_INCOME)
                                    screen.inGameScreen.settlementOverlay.timelineChartPanel.setHoverSampleForTest(2)
                                    screen.inGameScreen.onHudDirty()
                                    shot("01-settlement-timeline-income-1280x720")

                                    screen.inGameScreen.settlementOverlay.timelineChartPanel.selectMetric(MatchTimelineMetric.ARMY_VALUE)
                                    screen.inGameScreen.settlementOverlay.timelineChartPanel.setHoverSampleForTest(3)
                                    shot("02-settlement-timeline-army-1280x720")

                                    // Switch to replay (with elimination anchor @700 & income curves) and open floating replay chart!
                                    screen.launchCoordinator.leaveMatch()
                                    screen.launchCoordinator.replay(replayPath)
                                    phase = 2
                                }
                                2 -> {
                                    val rep = screen.activeMatchSession ?: return
                                    if (!rep.isReplaySession) return
                                    rep.seekReplayTo(1200L)
                                    screen.inGameScreen.stepClock.setPaused(true)
                                    screen.inGameScreen.replayChartOpen = true
                                    screen.inGameScreen.hudReplayChartOverlay.selectMetric(MatchTimelineMetric.TOTAL_INCOME)
                                    screen.inGameScreen.hudReplayChartOverlay.setHoverSampleForTest(2)
                                    screen.inGameScreen.onHudDirty()
                                    shot("03-replay-hud-timeline-overlay-1280x720")
                                    Gdx.app.exit()
                                }
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() = screen.dispose()
                }
                Lwjgl3Application(app, cfg)
                failure.get()?.let { throw it }
            }
            for (name in listOf(
                "01-settlement-timeline-income-1280x720.png",
                "02-settlement-timeline-army-1280x720.png",
                "03-replay-hud-timeline-overlay-1280x720.png",
            )) {
                assertTrue(Files.size(captureDir.resolve(name)) > 4_096L, "Missing or tiny capture $name")
            }
            assertEquals(3, Files.list(captureDir).use { it.count() })
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
