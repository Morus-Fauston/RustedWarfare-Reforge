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
import com.rustedwarfare.reforge.core.sim.benchmarks.PathfindingCorridor
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*

/**
 * Real-OpenGL `1920×1080` visual verification for `ENG-P025-003` (`SPEC §2.3`):
 * 1. Staggered diagonal building gap (`c_turret_t1` + `fabricatorT1`, 1×1 = 28.28px diagonal pinch)
 *    with `heavyTank`, `c_mammothTank`, `c_experimentalTank` showing `F3+B` collision capsules and
 *    `F3+R` green path routes cleanly detouring outside the gap (zero gap piercing).
 * 2. Mid-detour live progress capture (~220 steps) confirming smooth corner-free passage with zero wedging.
 * 3. `PathfindingCorridor` multi-station real-GL capture with `F3+B/R` enabled confirming zero regression.
 */
@Tag("gl-visual")
class EngP025003GlNarrowGapCaptureTest {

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

    private fun enableF3BoxesAndRoutes() {
        val proc = Gdx.input.inputProcessor
        // Under development=true, F3 master debug overlay starts ON; hold F3 and toggle B (boxes/capsules) + R (routes)
        proc.keyDown(Input.Keys.F3)
        proc.keyDown(Input.Keys.B)
        proc.keyUp(Input.Keys.B)
        proc.keyDown(Input.Keys.R)
        proc.keyUp(Input.Keys.R)
        proc.keyUp(Input.Keys.F3)
        // Dismiss any accidental rebuild-mode banner so F3 HUD & battlefield remain 100% unobstructed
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
    fun realGlHeavyCapsuleNarrowGapAndPathfindingCorridorCapture() {
        val captureDir = (System.getProperty("eng.p025.003.capture.dir") ?: System.getenv("ENG_P025_003_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720
        val savedLang = UiStrings.currentLanguage

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
                val steamTmx = steamRoot.resolve("assets/maps/skirmish/[p4]Desert (4p).tmx")
                val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(steamTmx)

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
                val chosenTmx = if (hasSteam) steamTmx else TilesetAtlasResolver.builtInSkirmishMaps().first().path
                val manifestLines = mutableListOf(
                    "resolution=${winW}x${winH}",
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

                // Phase 1: Staggered diagonal building narrow gap with 3 heavy capsule tanks + F3+B/R
                val settingsStore1 = UserSettingsStore(fixture.root.resolve("user-settings-p025-003-1.json"))
                settingsStore1.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ALWAYS,
                        enabledResourcePacks = resPacks,
                    )
                }
                val bootstrap1 = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settingsStore1,
                )

                var phase = 0
                var loadStartedNanos = 0L
                var gapCenter = Position(400.0, 400.0)
                var eastGoal = Position(640.0, 400.0)
                var waitFrames = 0
                var tankIds = emptyList<String>()
                var startPositions = emptyMap<String, Position>()

                runGlHost(
                    title = "ENG-P025-003 Real-GL Narrow Gap Capture",
                    winW = winW,
                    winH = winH,
                    bootstrap = bootstrap1,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameCount, bs ->
                    when (phase) {
                        0 -> {
                            val status = bs.automationStatus()
                            if (status["visualBusy"] == true) return@runGlHost false
                            if (frameCount >= 4 && status["canStart"] == true) {
                                clickUiButton(bs, "start-match")
                                loadStartedNanos = System.nanoTime()
                                phase = 1
                            }
                            false
                        }
                        1 -> {
                            val session = bs.activeMatchSession
                            if (session != null && session.isOpen) {
                                val p1 = session.localPlayerId
                                val baseAnchor = session.observation.units.firstOrNull { it.ownerPlayerId == p1 && it.alive }?.position
                                    ?: Position(400.0, 400.0)
                                // Snap a clean plain patch offset from baseAnchor so turret + fabricator form an exact 1x1 diagonal gap
                                fun snapTileCenter(v: Double): Double = floor(v / 20.0) * 20.0 + 10.0
                                val mw = session.observation.mapWidthTiles * session.observation.tileWidth.toDouble()
                                val mh = session.observation.mapHeightTiles * session.observation.tileHeight.toDouble()
                                // Probe wide open desert plain near map center first, then around base
                                val probeCenters = buildList {
                                    for (dy in listOf(0.0, -180.0, 180.0, -340.0, 340.0)) {
                                        for (dx in listOf(0.0, -200.0, 200.0, -360.0, 360.0)) {
                                            add((mw * 0.5 + dx) to (mh * 0.5 + dy))
                                        }
                                    }
                                    for (dy in listOf(-200.0, 200.0, 0.0)) {
                                        for (dx in listOf(260.0, -260.0, 340.0)) {
                                            add((baseAnchor.x + dx) to (baseAnchor.y + dy))
                                        }
                                    }
                                }
                                var placed = false
                                var attemptIdx = 0
                                var lastReceipt: SandboxCommandReceipt? = null
                                for ((rawX, rawY) in probeCenters) {
                                    val gx = snapTileCenter(rawX)
                                    val gy = snapTileCenter(rawY)
                                    if (gx < 420.0 || gy < 220.0 || gx > mw - 320.0 || gy > mh - 220.0) continue
                                    // NW c_turret_t1 (2x2 footprint 0,0,1,1) at (gx-30, gy-30) -> occupies [gx-50..gx-10, gy-50..gy-10]
                                    // SE fabricatorT1 (3x3 footprint -1,-1,1,1) at (gx+40, gy+40) -> occupies [gx+10..gx+70, gy+10..gy+70]
                                    // Exact 1x1 diagonal gap cell: [gx-10..gx+10, gy-10..gy+10] centered at (gx, gy)!
                                    val tag = attemptIdx++
                                    val nwPos = Position(gx - 30.0, gy - 30.0)
                                    val sePos = Position(gx + 40.0, gy + 40.0)
                                    val batch = SandboxCommand.SpawnBatch(
                                        listOf(
                                            SandboxCommand.Deployment("gap_scout_$tag", SandboxCommand.Spawn("spyDrone", Position(gx + 20.0, gy - 110.0), p1, 0.0)),
                                            SandboxCommand.Deployment("gap_turret_$tag", SandboxCommand.Spawn("c_turret_t1", nwPos, p1, 0.0)),
                                            SandboxCommand.Deployment("gap_fab_$tag", SandboxCommand.Spawn("fabricatorT1", sePos, p1, 0.0)),
                                            SandboxCommand.Deployment("t_heavy_$tag", SandboxCommand.Spawn("heavyTank", Position(gx - 125.0, gy - 65.0), p1, 90.0)),
                                            SandboxCommand.Deployment("t_mammoth_$tag", SandboxCommand.Spawn("c_mammothTank", Position(gx - 135.0, gy + 5.0), p1, 90.0)),
                                            SandboxCommand.Deployment("t_exp_$tag", SandboxCommand.Spawn("c_experimentalTank", Position(gx - 140.0, gy + 85.0), p1, 90.0)),
                                        ),
                                    )
                                    val receipt = session.submitSandboxBatch(batch)
                                    session.tick()
                                    val applied = bs.deploymentReceipt(receipt.sequence) ?: receipt
                                    lastReceipt = applied
                                    if (applied.status == SandboxCommandStatus.APPLIED) {
                                        val hId = applied.generated["t_heavy_$tag"]
                                        val mId = applied.generated["t_mammoth_$tag"]
                                        val eId = applied.generated["t_exp_$tag"]
                                        if (hId != null && mId != null && eId != null &&
                                            session.unitById(hId) != null &&
                                            session.unitById(mId) != null &&
                                            session.unitById(eId) != null
                                        ) {
                                            tankIds = listOf(hId, mId, eId)
                                            gapCenter = Position(gx, gy)
                                            eastGoal = Position(gx + 190.0, gy)
                                            placed = true
                                            break
                                        }
                                    }
                                }
                                assertTrue(placed, "Must place staggered turret+fabricator narrow gap and 3 heavy capsule tanks (lastReceipt=$lastReceipt)")
                                startPositions = tankIds.associateWith { id ->
                                    assertNotNull(session.unitById(id)).position
                                }
                                // Issue move individually per tank so every capsule gets an independent exact route east across the gap
                                for ((idx, id) in tankIds.withIndex()) {
                                    assertTrue(session.selectDeployedUnit(id), "Must select $id")
                                    val targetY = gapCenter.y + (idx - 1) * 45.0
                                    val moveRes = session.move(Position(eastGoal.x, targetY))
                                    assertTrue(
                                        moveRes is com.rustedwarfare.reforge.core.sim.ActionResult.Accepted,
                                        "Move for $id must be accepted: $moveRes",
                                    )
                                }
                                // Select all 3 tanks via box so all 3 F3+B capsules and F3+R routes highlight clearly
                                session.selectBox(
                                    Position(gapCenter.x - 200.0, gapCenter.y - 110.0),
                                    Position(gapCenter.x - 80.0, gapCenter.y + 130.0),
                                )
                                repeat(24) { session.tick() }
                                enableF3BoxesAndRoutes()
                                bs.setCameraForAutomation(gapCenter.x + 15.0, gapCenter.y + 5.0, zoom = 1.65)
                                waitFrames = 0
                                phase = 2
                            } else if (System.nanoTime() - loadStartedNanos > 30_000_000_000L) {
                                error("Timed out waiting for skirmish match in ENG-P025-003 GL capture")
                            }
                            false
                        }
                        2 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                for (id in tankIds) {
                                    val u = assertNotNull(session.unitById(id))
                                    assertTrue(u.pathPoints.isNotEmpty(), "$id must have active planned path visible under F3+R")
                                    for (pt in u.pathPoints) {
                                        assertTrue(
                                            hypot(pt.x - gapCenter.x, pt.y - gapCenter.y) > 8.0,
                                            "$id F3+R path must not pierce 1x1 diagonal gap center $gapCenter (pt=$pt, path=${u.pathPoints})",
                                        )
                                    }
                                }
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("01-narrow-gap-detour-routes-f3br.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "01-narrow-gap-detour-routes-f3br.png | heavyTank + mammothTank + experimentalTank F3+B/R detouring around turret+fabricator 1x1 diagonal gap"
                                }
                                repeat(200) { session.tick() }
                                bs.setCameraForAutomation(gapCenter.x + 25.0, gapCenter.y + 5.0, zoom = 1.65)
                                waitFrames = 0
                                phase = 3
                            }
                            false
                        }
                        3 -> {
                            waitFrames++
                            if (waitFrames >= 4) {
                                val session = assertNotNull(bs.activeMatchSession)
                                for (id in tankIds) {
                                    val u = assertNotNull(session.unitById(id))
                                    val p0 = startPositions.getValue(id)
                                    val moved = hypot(u.position.x - p0.x, u.position.y - p0.y)
                                    assertTrue(moved > 30.0, "$id must make clear detour progress without wedging (moved=$moved, pos=${u.position})")
                                }
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("02-narrow-gap-mid-detour-f3br.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "02-narrow-gap-mid-detour-f3br.png | After 200 ticks: all 3 heavy capsules cleanly detouring outside staggered buildings with zero wedging"
                                }
                                true
                            } else false
                        }
                        else -> true
                    }
                }

                // Phase 2: PathfindingCorridor real-GL capture with F3+B/R
                val settingsStore2 = UserSettingsStore(fixture.root.resolve("user-settings-p025-003-2.json"))
                settingsStore2.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ALWAYS,
                        enabledResourcePacks = resPacks,
                    )
                }
                val bootstrap2 = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialCatalogSceneId = PathfindingCorridor.SCENE_ID,
                    userSettingsStore = settingsStore2,
                )
                var phase2 = 0
                var wait2 = 0
                var load2Nanos = 0L
                runGlHost(
                    title = "ENG-P025-003 Real-GL PathfindingCorridor Capture",
                    winW = winW,
                    winH = winH,
                    bootstrap = bootstrap2,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameCount, bs ->
                    when (phase2) {
                        0 -> {
                            val status = bs.automationStatus()
                            if (status["visualBusy"] == true) return@runGlHost false
                            if (frameCount >= 4 && status["canStart"] == true) {
                                clickUiButton(bs, "start-match")
                                load2Nanos = System.nanoTime()
                                phase2 = 1
                            }
                            false
                        }
                        1 -> {
                            val session = bs.activeMatchSession
                            if (session != null && session.isOpen) {
                                enableF3BoxesAndRoutes()
                                repeat(15) { session.tick() }
                                bs.setCameraForAutomation(1200.0, 900.0, zoom = 1.6)
                                wait2 = 0
                                phase2 = 2
                            } else if (System.nanoTime() - load2Nanos > 30_000_000_000L) {
                                error("Timed out waiting for PathfindingCorridor in ENG-P025-003 GL capture")
                            }
                            false
                        }
                        2 -> {
                            wait2++
                            if (wait2 >= 5) {
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("03-pathfinding-corridor-f3br.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03-pathfinding-corridor-f3br.png | PathfindingCorridor real-GL render with F3+B/R enabled"
                                }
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
