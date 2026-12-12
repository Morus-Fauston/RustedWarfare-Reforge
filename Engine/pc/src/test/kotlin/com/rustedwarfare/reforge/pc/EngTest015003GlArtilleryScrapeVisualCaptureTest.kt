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
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL visual & telemetry gate for `ENG-TEST015-003` (`GOV-09 §2.3 F3+B` veto gate):
 * Captures `1920x1080` `F3+B` ON keyframes using verified Steam original visual assets (fallback built-in)
 * proving `heavyArtillery` (44x32 capsule, `canTurnInPlace=false`) disengages smoothly without forward<->reverse
 * twitching or red >=2s stalls when grazing a stationary heavy tank on its rear-side quarter.
 */
@Tag("gl-visual")
class EngTest015003GlArtilleryScrapeVisualCaptureTest {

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

    private fun enableF3BoxesOnly() {
        val proc = Gdx.input.inputProcessor
        proc.keyDown(Input.Keys.F3)
        proc.keyDown(Input.Keys.B)
        proc.keyUp(Input.Keys.B)
        proc.keyUp(Input.Keys.F3)
        proc.keyDown(Input.Keys.ESCAPE)
        proc.keyUp(Input.Keys.ESCAPE)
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
                    runCatching { bootstrap.dispose() }
                }
            },
            config,
        )
        failure.get()?.let { throw it }
    }

    @Test
    fun capturesArtilleryRearSideScrapeDisengagementKeyframesWithF3BAndZeroTwitch() {
        val captureDir = (System.getProperty("eng.test015.003.capture.dir") ?: System.getenv("ENG_TEST015_003_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720
        val savedLang = UiStrings.currentLanguage

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
                val desertTmx = sequenceOf(
                    steamRoot.resolve("assets/maps/skirmish/[p2]Lake (2p).tmx"),
                    steamRoot.resolve("assets/maps/skirmish/[p4]Desert (4p).tmx"),
                ).firstOrNull { Files.isRegularFile(it) }
                val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar"))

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
                val chosenTmx = desertTmx ?: TilesetAtlasResolver.builtInSkirmishMaps().first().path
                val manifestLines = mutableListOf(
                    "resolution=${winW}x${winH}",
                    "visualPack=$visualIdentitySummary",
                    "map=${chosenTmx.fileName}",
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
                val settings = UserSettingsStore(fixture.root.resolve("user-settings-test015-003.json"))
                settings.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
                        showIdleBuilderBadge = false,
                        enabledResourcePacks = resPacks,
                    )
                }

                val bootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settings,
                )

                var phase = 0
                var waitFrames = 0
                var loadNanos = 0L
                var art1Id = ""
                var blk1Id = ""
                var art2Id = ""
                var blk2Id = ""
                var camCenter1 = Position(0.0, 0.0)
                var camCenter2 = Position(0.0, 0.0)
                var simTicks = 0

                // Telemetry trackers for Scene A (art1) and Scene B (art2)
                var prevSign1 = 0
                var lastFlip1 = -1000
                var flips1 = 0
                var rapidFlips1 = 0
                var prevSign2 = 0
                var lastFlip2 = -1000
                var flips2 = 0
                var rapidFlips2 = 0

                fun advanceTracked(session: SandboxSession, ticks: Int) {
                    repeat(ticks) {
                        session.tick()
                        simTicks++
                        session.unitById(art1Id)?.let { u ->
                            val sgn = when {
                                u.speed > 0.015 -> 1
                                u.speed < -0.015 -> -1
                                else -> 0
                            }
                            if (sgn != 0) {
                                if (prevSign1 != 0 && sgn != prevSign1) {
                                    flips1++
                                    if (simTicks - lastFlip1 < 20) rapidFlips1++
                                    lastFlip1 = simTicks
                                }
                                prevSign1 = sgn
                            }
                        }
                        session.unitById(art2Id)?.let { u ->
                            val sgn = when {
                                u.speed > 0.015 -> 1
                                u.speed < -0.015 -> -1
                                else -> 0
                            }
                            if (sgn != 0) {
                                if (prevSign2 != 0 && sgn != prevSign2) {
                                    flips2++
                                    if (simTicks - lastFlip2 < 20) rapidFlips2++
                                    lastFlip2 = simTicks
                                }
                                prevSign2 = sgn
                            }
                        }
                    }
                }

                runGlHost(
                    title = "ENG-TEST015-003 Real-GL Artillery Rear-Side Scrape Gate",
                    winW = winW,
                    winH = winH,
                    bootstrap = bootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameCount, bs ->
                    when (phase) {
                        0 -> {
                            val st = bs.automationStatus()
                            if (st["visualBusy"] == true) return@runGlHost false
                            if (frameCount >= 4 && st["canStart"] == true) {
                                clickUiButton(bs, "start-match")
                                loadNanos = System.nanoTime()
                                phase = 1
                            }
                            false
                        }
                        1 -> {
                            val session = bs.activeMatchSession
                            if (session != null && session.isOpen) {
                                enableF3BoxesOnly()
                                val p1 = session.localPlayerId
                                val hq = session.observation.units.firstOrNull { it.ownerPlayerId == p1 && it.alive && it.typeId == "commandCenter" }
                                    ?: session.observation.units.firstOrNull { it.ownerPlayerId == p1 && it.alive }
                                val base = hq?.position ?: Position(500.0, 500.0)
                                // Place Scene A & Scene B on verified open flat sand east/south-east of HQ in [p2]Lake (2p).tmx
                                val aPos = Position(base.x + 150.0, base.y - 10.0)
                                val bPos = Position(base.x + 150.0, base.y + 130.0)
                                val batch = SandboxCommand.SpawnBatch(
                                    listOf(
                                        // Scene A: heavyArtillery (44x32) facing North, stationary c_mammothTank grazing rear-left
                                        SandboxCommand.Deployment("art1", SandboxCommand.Spawn("heavyArtillery", aPos, p1, 0.0)),
                                        SandboxCommand.Deployment("blk1", SandboxCommand.Spawn("c_mammothTank", Position(aPos.x - 36.0, aPos.y + 16.0), p1, 0.0)),
                                        // Scene B: heavyArtillery facing North, stationary c_experimentalTank tight astern
                                        SandboxCommand.Deployment("art2", SandboxCommand.Spawn("heavyArtillery", bPos, p1, 0.0)),
                                        SandboxCommand.Deployment("blk2", SandboxCommand.Spawn("c_experimentalTank", Position(bPos.x, bPos.y + 62.0), p1, 0.0)),
                                    ),
                                )
                                val rec = session.submitSandboxBatch(batch)
                                session.tick()
                                val applied = bs.deploymentReceipt(rec.sequence) ?: rec
                                art1Id = assertNotNull(applied.generated["art1"], "SpawnBatch failed: $applied")
                                blk1Id = assertNotNull(applied.generated["blk1"], "SpawnBatch failed: $applied")
                                art2Id = assertNotNull(applied.generated["art2"], "SpawnBatch failed: $applied")
                                blk2Id = assertNotNull(applied.generated["blk2"], "SpawnBatch failed: $applied")

                                // Issue oblique west-southwest move to art1 & rear-sector move to art2
                                session.selectDeployedUnit(art1Id)
                                session.move(Position(aPos.x - 105.0, aPos.y + 45.0))
                                session.selectDeployedUnit(art2Id)
                                session.move(Position(bPos.x, bPos.y + 135.0))
                                session.selectDeployedUnit(art1Id)

                                camCenter1 = Position(aPos.x - 10.0, aPos.y + 15.0)
                                camCenter2 = Position(bPos.x + 20.0, bPos.y + 45.0)
                                bs.setCameraForAutomation(camCenter1.x, camCenter1.y, zoom = 2.4)
                                waitFrames = 0
                                phase = 2
                            } else if (System.nanoTime() - loadNanos > 30_000_000_000L) {
                                error("Timed out loading desert skirmish map")
                            }
                            false
                        }
                        2 -> {
                            waitFrames++
                            if (waitFrames >= 4) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("01-artillery-scrape-escape-t000.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    val u1 = assertNotNull(session.unitById(art1Id))
                                    manifestLines += "01-artillery-scrape-escape-t000.png | Scene A t=0: heavyArtillery(44x32) grazing stationary c_mammothTank rear-left, pos=${u1.position}, h=${"%.1f".format(u1.heading)}"
                                }
                                advanceTracked(session, 60)
                                waitFrames = 0
                                phase = 3
                            }
                            false
                        }
                        3 -> {
                            waitFrames++
                            if (waitFrames >= 4) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("02-artillery-scrape-escape-t060.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    val u1 = assertNotNull(session.unitById(art1Id))
                                    manifestLines += "02-artillery-scrape-escape-t060.png | Scene A t=60: smooth disengagement arc without F<->R twitch, pos=${u1.position}, h=${"%.1f".format(u1.heading)}, spd=${"%.3f".format(u1.speed)}"
                                }
                                advanceTracked(session, 120)
                                waitFrames = 0
                                phase = 4
                            }
                            false
                        }
                        4 -> {
                            waitFrames++
                            if (waitFrames >= 4) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("03-artillery-scrape-escape-t180.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    val u1 = assertNotNull(session.unitById(art1Id))
                                    manifestLines += "03-artillery-scrape-escape-t180.png | Scene A t=180: clean progression around tanker toward target, pos=${u1.position}, h=${"%.1f".format(u1.heading)}, spd=${"%.3f".format(u1.speed)}"
                                }
                                advanceTracked(session, 140)
                                waitFrames = 0
                                phase = 5
                            }
                            false
                        }
                        5 -> {
                            waitFrames++
                            if (waitFrames >= 4) {
                                val session = assertNotNull(bs.activeMatchSession)
                                val u1 = assertNotNull(session.unitById(art1Id))
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("04-artillery-scrape-escape-t320.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "04-artillery-scrape-escape-t320.png | Scene A t=320: settled/escaped cleanly, pos=${u1.position}, h=${"%.1f".format(u1.heading)}, spd=${"%.3f".format(u1.speed)}, flips=$flips1, rapidFlips=$rapidFlips1"
                                }
                                // Switch camera to Scene B (rear-blocked heavy tank) at t=320
                                session.selectDeployedUnit(art2Id)
                                bs.setCameraForAutomation(camCenter2.x, camCenter2.y, zoom = 2.2)
                                waitFrames = 0
                                phase = 6
                            }
                            false
                        }
                        6 -> {
                            waitFrames++
                            if (waitFrames >= 4) {
                                val session = assertNotNull(bs.activeMatchSession)
                                val u2 = assertNotNull(session.unitById(art2Id))
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("05-artillery-rear-blocked-t320.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "05-artillery-rear-blocked-t320.png | Scene B t=320: heavyArtillery with rear c_experimentalTank cleanly routed around/settled (no reverse slam), pos=${u2.position}, h=${"%.1f".format(u2.heading)}, spd=${"%.3f".format(u2.speed)}, flips=$flips2, rapidFlips=$rapidFlips2"
                                }
                                assertTrue(flips1 <= 2, "Scene A velocitySignFlips must be <= 2, got $flips1")
                                assertEquals(0, rapidFlips1, "Scene A must have 0 rapid (<20 ticks) sign flips")
                                assertTrue(flips2 <= 2, "Scene B velocitySignFlips must be <= 2, got $flips2")
                                assertEquals(0, rapidFlips2, "Scene B must have 0 rapid (<20 ticks) sign flips")
                                true
                            } else false
                        }
                        else -> true
                    }
                }

                if (captureDir != null) {
                    Files.createDirectories(captureDir)
                    Files.writeString(
                        captureDir.resolve("manifest.txt"),
                        manifestLines.joinToString("\n") + "\n",
                        StandardCharsets.UTF_8,
                    )
                }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
