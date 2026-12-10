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
import com.rustedwarfare.reforge.core.sim.benchmarks.PathfindingCorridor
import com.rustedwarfare.reforge.core.sim.benchmarks.UnitExhibitionGallery
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL visual gate for `ENG-P027-005` (`GOV-09 §2.3` mandatory independent visual review):
 * Prioritizes verified local original RW assets when installed (fallback built-in otherwise) to capture:
 * - Unit Exhibition Gallery (`F3+B` ON, unselected & selected):
 *   1-2. 4 restored regular land capsules (`heavyTank`, `c_artillery`, `heavyArtillery`, `c_mammothTank`);
 *   3-4. 4 restored regular naval/sub capsules (`gunBoat`, `builderShip`, `missileShip`, `attackSubmarine`);
 *   5-7. All 15 large slender ships/subs/experimentals (`battleShip`, `heavyBattleship`, `heavySub`,
 *        `heavyAAShip`, `heavyMissileShip`, `experiementalCarrier`, `nautilusSubmarine*`,
 *        `c_experimentalTank`, `experimentalHoverTank`, `experimentalGunship*`, `experimentalSpider`, `modularSpider`);
 * - Pathfinding Corridor (`F3+B` ON, dynamic marching frames):
 *   8. Station 1 multi-gate split + Station 3 mixed overtake;
 *   9. Station 7 slender bay maneuvering & buoyant surfacing.
 */
@Tag("gl-visual")
class EngP027005GlThreeTierWireframeVisualCaptureTest {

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

    private fun toggleF3Boxes() {
        val proc = Gdx.input.inputProcessor
        proc.keyDown(Input.Keys.F3)
        proc.keyDown(Input.Keys.B)
        proc.keyUp(Input.Keys.B)
        proc.keyUp(Input.Keys.F3)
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

    private fun focusOnTypes(
        bs: BootstrapScreen,
        session: SandboxSession,
        typeIds: Set<String>,
        zoom: Double,
        xBias: Double = 0.0,
        viewportHeightPx: Int = 1080,
    ): List<com.rustedwarfare.reforge.core.sim.UnitObservation> {
        val matches = session.observation.units.filter { it.alive && it.typeId in typeIds && it.attachment == null }
        assertTrue(matches.isNotEmpty(), "Expected units of types $typeIds in scene")
        val minX = matches.minOf { it.position.x }
        val colA = matches.filter { it.position.x <= minX + 360.0 }
        val cx = (colA.minOf { it.position.x } + colA.maxOf { it.position.x }) * 0.5 + xBias
        val cy = (colA.minOf { it.position.y } + colA.maxOf { it.position.y }) * 0.5
        val maxSpanY = colA.maxOf { kotlin.math.abs(it.position.y - cy) }
        val effectiveZoom = if (maxSpanY > 1.0) minOf(zoom, (viewportHeightPx * 0.42) / maxSpanY) else zoom
        val halfVisibleY = (viewportHeightPx * 0.46) / effectiveZoom
        for (u in colA) {
            assertTrue(
                kotlin.math.abs(u.position.y - cy) <= halfVisibleY,
                "Target ${u.unitId} (${u.typeId}) at y=${u.position.y} outside safe viewport around cy=$cy (half=$halfVisibleY, zoom=$effectiveZoom)",
            )
        }
        bs.setCameraForAutomation(cx, cy, zoom = effectiveZoom)
        return colA
    }

    private fun clearSelection(session: SandboxSession) {
        session.select(com.rustedwarfare.reforge.core.sim.Position(-9999.0, -9999.0), SelectionMode.REPLACE)
    }

    private fun selectUnits(session: SandboxSession, units: List<com.rustedwarfare.reforge.core.sim.UnitObservation>) {
        clearSelection(session)
        for ((idx, u) in units.withIndex()) {
            session.select(u.position, if (idx == 0) SelectionMode.REPLACE else SelectionMode.ADD)
        }
    }

    @Test
    fun realGlThreeTierWireframeExhibitionAndCorridorCapture() {
        val captureDir = (System.getProperty("eng.p027.005.capture.dir") ?: System.getenv("ENG_P027_005_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720
        val savedLang = UiStrings.currentLanguage

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
                val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar"))
                val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                    .map { it.toAbsolutePath().normalize() }
                    .first {
                        Files.isRegularFile(
                            it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
                        )
                    }
                val reforgeCoreRoot = repoRoot.resolve(
                    "Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}",
                )
                val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
                val visualIdentitySummary = if (hasSteam) {
                    val prep = backend.prepare(backend.initialSelection)
                    "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
                } else {
                    "PLACEHOLDER(built-in)"
                }
                val resPacks = if (hasSteam) {
                    listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                } else {
                    listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                }
                val manifestLines = mutableListOf(
                    "resolution=${winW}x${winH}",
                    "visualPack=$visualIdentitySummary",
                    "version=${ReforgeVersion.DISPLAY_VERSION}",
                )
                val noopSoundFactory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = 1L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }

                // =========================================================================
                // Phase 1: Unit Exhibition Gallery (F3+B ON - unselected & selected)
                // =========================================================================
                val settings1 = UserSettingsStore(fixture.root.resolve("user-settings-p027-005-1.json"))
                settings1.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
                        showIdleBuilderBadge = false,
                        enabledResourcePacks = resPacks,
                    )
                }
                val galleryBootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialCatalogSceneId = UnitExhibitionGallery.SCENE_ID,
                    userSettingsStore = settings1,
                )

                var phase = 0
                var loadNanos = 0L
                var waitFrames = 0
                var activeFocusUnits: List<com.rustedwarfare.reforge.core.sim.UnitObservation> = emptyList()

                runGlHost(
                    title = "ENG-P027-005 Real-GL Exhibition 3-Tier F3+B",
                    winW = winW,
                    winH = winH,
                    bootstrap = galleryBootstrap,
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
                                repeat(135) { session.tick() }
                                waitFrames = 0
                                phase = 2
                            } else if (System.nanoTime() - loadNanos > 45_000_000_000L) {
                                error("Timed out loading UnitExhibitionGallery")
                            }
                            false
                        }
                        2 -> {
                            val btns = uiButtons(bs)
                            waitFrames++
                            if ("settlement-spectate" in btns || waitFrames >= 240) {
                                if ("settlement-spectate" in btns) clickUiButton(bs, "settlement-spectate")
                                val session = assertNotNull(bs.activeMatchSession)
                                clearSelection(session)
                                toggleF3Boxes()
                                // Split 4 restored land capsules into 2 tight pairs so all 4 types are 100% centered and visible
                                activeFocusUnits = focusOnTypes(
                                    bs, session,
                                    setOf("heavyTank", "heavyArtillery"),
                                    zoom = 1.75,
                                    xBias = 120.0,
                                )
                                waitFrames = 0
                                phase = 3
                            }
                            false
                        }
                        3 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("01a-gallery-restored-land-heavy-f3b-unselected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "01a-gallery-restored-land-heavy-f3b-unselected.png | F3+B ON unselected: restored land capsules heavyTank (36x26) & heavyArtillery (44x32)"
                                }
                                selectUnits(session, activeFocusUnits)
                                waitFrames = 0
                                phase = 4
                            }
                            false
                        }
                        4 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("02a-gallery-restored-land-heavy-f3b-selected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "02a-gallery-restored-land-heavy-f3b-selected.png | F3+B ON selected: heavyTank & heavyArtillery with 125% weak-soft breathing dashed ring"
                                }
                                clearSelection(session)
                                activeFocusUnits = focusOnTypes(
                                    bs, session,
                                    setOf("c_artillery"),
                                    zoom = 1.85,
                                    xBias = 120.0,
                                    viewportHeightPx = winH,
                                )
                                waitFrames = 0
                                phase = 45
                            }
                            false
                        }
                        45 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("01b-gallery-restored-land-artillery-f3b-unselected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "01b-gallery-restored-land-artillery-f3b-unselected.png | F3+B ON unselected: restored land capsule c_artillery (44x30, centered)"
                                }
                                selectUnits(session, activeFocusUnits)
                                waitFrames = 0
                                phase = 46
                            }
                            false
                        }
                        46 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("02b-gallery-restored-land-artillery-f3b-selected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "02b-gallery-restored-land-artillery-f3b-selected.png | F3+B ON selected: c_artillery with 125% weak-soft breathing dashed ring"
                                }
                                clearSelection(session)
                                activeFocusUnits = focusOnTypes(
                                    bs, session,
                                    setOf("c_mammothTank"),
                                    zoom = 1.85,
                                    xBias = 120.0,
                                    viewportHeightPx = winH,
                                )
                                waitFrames = 0
                                phase = 47
                            }
                            false
                        }
                        47 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("01c-gallery-restored-land-mammoth-f3b-unselected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "01c-gallery-restored-land-mammoth-f3b-unselected.png | F3+B ON unselected: restored land capsule c_mammothTank (50x36, centered)"
                                }
                                selectUnits(session, activeFocusUnits)
                                waitFrames = 0
                                phase = 48
                            }
                            false
                        }
                        48 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("02c-gallery-restored-land-mammoth-f3b-selected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "02c-gallery-restored-land-mammoth-f3b-selected.png | F3+B ON selected: c_mammothTank with 125% weak-soft breathing dashed ring"
                                }
                                clearSelection(session)
                                activeFocusUnits = focusOnTypes(
                                    bs, session,
                                    setOf("gunBoat", "builderShip", "missileShip", "attackSubmarine"),
                                    zoom = 1.85,
                                    xBias = 130.0,
                                    viewportHeightPx = winH,
                                )
                                waitFrames = 0
                                phase = 5
                            }
                            false
                        }
                        5 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("03-gallery-restored-naval-capsules-f3b-unselected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "03-gallery-restored-naval-capsules-f3b-unselected.png | F3+B ON unselected: 4 restored naval/sub capsules (100% capsule + fine coral inscribed circle core)"
                                }
                                selectUnits(session, activeFocusUnits)
                                waitFrames = 0
                                phase = 6
                            }
                            false
                        }
                        6 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("04-gallery-restored-naval-capsules-f3b-selected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "04-gallery-restored-naval-capsules-f3b-selected.png | F3+B ON selected: 4 restored naval/sub capsules with 125% breathing dashed ring"
                                }
                                clearSelection(session)
                                focusOnTypes(
                                    bs, session,
                                    setOf("battleShip", "heavyBattleship", "heavySub", "heavyAAShip", "heavyMissileShip"),
                                    zoom = 1.25,
                                    xBias = 140.0,
                                    viewportHeightPx = winH,
                                )
                                waitFrames = 0
                                phase = 7
                            }
                            false
                        }
                        7 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("05-gallery-large-warships-subs-f3b-unselected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "05-gallery-large-warships-subs-f3b-unselected.png | F3+B ON unselected: Large warships & heavySub (100% capsule + 68%-70% concentric shrunk capsule rigid core)"
                                }
                                activeFocusUnits = focusOnTypes(
                                    bs, session,
                                    setOf("experiementalCarrier"),
                                    zoom = 1.65,
                                    xBias = 140.0,
                                )
                                selectUnits(session, activeFocusUnits)
                                waitFrames = 0
                                phase = 8
                            }
                            false
                        }
                        8 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("06a-gallery-carrier-f3b-selected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "06a-gallery-carrier-f3b-selected.png | F3+B ON selected: experiementalCarrier (140x44 capsule + 68% shrunk capsule core + 125% breathing dashed ring)"
                                }
                                activeFocusUnits = focusOnTypes(
                                    bs, session,
                                    setOf("nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand"),
                                    zoom = 1.60,
                                    xBias = 140.0,
                                )
                                selectUnits(session, activeFocusUnits)
                                waitFrames = 0
                                phase = 85
                            }
                            false
                        }
                        85 -> {
                            if (++waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("06b-gallery-nautilus-f3b-selected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "06b-gallery-nautilus-f3b-selected.png | F3+B ON selected: 3 Nautilus forms (86x34 capsule + 70% shrunk capsule core + 125% breathing dashed ring)"
                                }
                                clearSelection(session)
                                val giants = focusOnTypes(
                                    bs, session,
                                    setOf("c_experimentalTank", "experimentalHoverTank", "experimentalSpider", "modularSpider", "experimentalGunship", "experimentalGunshipLanded"),
                                    zoom = 1.15,
                                    xBias = 220.0,
                                    viewportHeightPx = winH,
                                )
                                assertTrue(giants.isNotEmpty())
                                waitFrames = 0
                                phase = 9
                            }
                            false
                        }
                        9 -> {
                            if (++waitFrames >= 5) {
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("07-gallery-experimental-giants-f3b-unselected.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "07-gallery-experimental-giants-f3b-unselected.png | F3+B ON unselected: Experimental land/hover/gunship/spider giants (100% capsule + 70%-72% shrunk capsule rigid core)"
                                }
                                true
                            } else false
                        }
                        else -> true
                    }
                }

                // =========================================================================
                // Phase 2: Pathfinding Corridor (F3+B ON - dense marching & slender bay)
                // =========================================================================
                val settings2 = UserSettingsStore(fixture.root.resolve("user-settings-p027-005-2.json"))
                settings2.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
                        showIdleBuilderBadge = false,
                        enabledResourcePacks = resPacks,
                    )
                }
                val corridorBootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialCatalogSceneId = PathfindingCorridor.SCENE_ID,
                    userSettingsStore = settings2,
                )

                var cPhase = 0
                var cLoadNanos = 0L
                var cWait = 0

                runGlHost(
                    title = "ENG-P027-005 Real-GL PathfindingCorridor F3+B",
                    winW = winW,
                    winH = winH,
                    bootstrap = corridorBootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameCount, bs ->
                    when (cPhase) {
                        0 -> {
                            val st = bs.automationStatus()
                            if (st["visualBusy"] == true) return@runGlHost false
                            if (frameCount >= 4 && st["canStart"] == true) {
                                clickUiButton(bs, "start-match")
                                cLoadNanos = System.nanoTime()
                                cPhase = 1
                            }
                            false
                        }
                        1 -> {
                            val session = bs.activeMatchSession
                            if (session != null && session.isOpen) {
                                // Issue exact PathfindingCorridor orders via live SandboxSession commands (Stations 1, 3, and full 7A/7B/7C/7D)
                                val s1Units = session.observation.units.filter { it.alive && it.unitId.startsWith("s1-tank-") }
                                if (s1Units.isNotEmpty()) {
                                    selectUnits(session, s1Units)
                                    session.command(com.rustedwarfare.reforge.core.sim.Position(1180.0, 220.0))
                                }
                                val s3Units = session.observation.units.filter { it.alive && it.unitId.startsWith("s3-") }
                                if (s3Units.isNotEmpty()) {
                                    selectUnits(session, s3Units)
                                    session.command(com.rustedwarfare.reforge.core.sim.Position(1060.0, 640.0))
                                }
                                // 7A: West cliff dock reactive K-Turn escape straight East out of cove
                                val s7Kturn = assertNotNull(session.observation.units.firstOrNull { it.alive && it.unitId == "s7-kturn-ship" })
                                selectUnits(session, listOf(s7Kturn))
                                session.command(com.rustedwarfare.reforge.core.sim.Position(410.0, 1590.0))

                                // 7B: Heavy battleship sharp south-east turn sweeping adjacent light boats
                                val s7Sweep = assertNotNull(session.observation.units.firstOrNull { it.alive && it.unitId == "s7-sweep-ship" })
                                selectUnits(session, listOf(s7Sweep))
                                session.command(com.rustedwarfare.reforge.core.sim.Position(860.0, 1600.0))

                                // 7C: Submarine buoyant surfacing push beneath 3 packed surface craft + pack move
                                val s7SubInit = assertNotNull(session.observation.units.firstOrNull { it.alive && it.unitId == "s7-sub" })
                                clearSelection(session)
                                session.selectBox(
                                    com.rustedwarfare.reforge.core.sim.Position(s7SubInit.position.x - 16.0, s7SubInit.position.y - 16.0),
                                    com.rustedwarfare.reforge.core.sim.Position(s7SubInit.position.x + 16.0, s7SubInit.position.y + 16.0),
                                    SelectionMode.REPLACE,
                                )
                                assertTrue(session.retainSelectedType("attackSubmarine"), "Must isolate s7-sub via box+type selection")
                                assertNotNull(session.submarineDepth(surface = true), "s7-sub surface command must be accepted")
                                session.command(com.rustedwarfare.reforge.core.sim.Position(975.0, 1735.0))

                                val s7Pack = session.observation.units.filter { it.alive && it.unitId.startsWith("s7-pack-") }
                                if (s7Pack.isNotEmpty()) {
                                    selectUnits(session, s7Pack)
                                    session.command(com.rustedwarfare.reforge.core.sim.Position(920.0, 1820.0))
                                }
                                // 7D: 3-battleship parallel fleet -> S-channel -> 180° U-bend -> North anchorage
                                val s7Fleet = session.observation.units.filter { it.alive && it.unitId.startsWith("s7-fleet-") }
                                if (s7Fleet.isNotEmpty()) {
                                    selectUnits(session, s7Fleet)
                                    session.command(com.rustedwarfare.reforge.core.sim.Position(2330.0, 1385.0))
                                }
                                clearSelection(session)
                                // Advance to active mid-transit congestion across Stations 1, 3, and 7A/7B/7C/7D
                                repeat(240) { session.tick() }
                                // Verify Station 7A/7B/7C units actually executed live movement/surfacing
                                val s7KturnNow = assertNotNull(session.observation.units.firstOrNull { it.alive && it.unitId == "s7-kturn-ship" })
                                val s7SweepNow = assertNotNull(session.observation.units.firstOrNull { it.alive && it.unitId == "s7-sweep-ship" })
                                assertTrue(
                                    kotlin.math.hypot(s7KturnNow.position.x - s7Kturn.position.x, s7KturnNow.position.y - s7Kturn.position.y) > 15.0,
                                    "s7-kturn-ship must actively execute K-turn escape",
                                )
                                assertTrue(
                                    kotlin.math.hypot(s7SweepNow.position.x - s7Sweep.position.x, s7SweepNow.position.y - s7Sweep.position.y) > 15.0,
                                    "s7-sweep-ship must actively execute sweep turn",
                                )
                                cWait = 0
                                cPhase = 2
                            } else if (System.nanoTime() - cLoadNanos > 45_000_000_000L) {
                                error("Timed out loading PathfindingCorridor")
                            }
                            false
                        }
                        2 -> {
                            val btns = uiButtons(bs)
                            cWait++
                            if ("settlement-spectate" in btns || cWait >= 12) {
                                if ("settlement-spectate" in btns) clickUiButton(bs, "settlement-spectate")
                                toggleF3Boxes()
                                // Focus Station 1 multi-gate split + Station 3 mixed overtake mid-transit
                                bs.setCameraForAutomation(760.0, 420.0, zoom = 1.25)
                                cWait = 0
                                cPhase = 3
                            }
                            false
                        }
                        3 -> {
                            if (++cWait >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("08-corridor-s1-s3-dense-passing-f3b.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "08-corridor-s1-s3-dense-passing-f3b.png | F3+B ON: PathfindingCorridor Stations 1 & 3 active multi-gate split & mixed overtake at step=${session.observation.stepIndex}"
                                }
                                // Capture 7A (K-Turn), 7B (Sweep), 7C (Buoyant surfaced submarine) mid-maneuver
                                val sub = session.observation.units.firstOrNull { it.unitId == "s7-sub" && it.alive }
                                assertTrue(sub != null && sub.height >= -0.5, "s7-sub must have surfaced via buoyant push, height=${sub?.height}")
                                bs.setCameraForAutomation(660.0, 1660.0, zoom = 1.35)
                                cWait = 0
                                cPhase = 4
                            }
                            false
                        }
                        4 -> {
                            if (++cWait >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("09a-corridor-s7-kturn-sweep-sub-f3b.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "09a-corridor-s7-kturn-sweep-sub-f3b.png | F3+B ON: PathfindingCorridor Station 7A (K-Turn), 7B (sweep), 7C (surfaced sub buoyant push) active at step=${session.observation.stepIndex}"
                                }
                                // Advance further so 7D 3-battleship parallel fleet is actively rounding the S-channel / 180° U-bend
                                repeat(420) { session.tick() }
                                val fleet = session.observation.units.filter { it.alive && it.unitId.startsWith("s7-fleet-") }
                                assertTrue(fleet.isNotEmpty())
                                val fCx = fleet.map { it.position.x }.average()
                                val fCy = fleet.map { it.position.y }.average()
                                bs.setCameraForAutomation(fCx, fCy, zoom = 1.25)
                                cWait = 0
                                cPhase = 5
                            }
                            false
                        }
                        5 -> {
                            if (++cWait >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(captureDir.resolve("09b-corridor-s7-fleet-bend-f3b.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                    manifestLines += "09b-corridor-s7-fleet-bend-f3b.png | F3+B ON: PathfindingCorridor Station 7D 3-battleship parallel fleet rounding S-channel/U-bend at step=${session.observation.stepIndex}"
                                }
                                true
                            } else false
                        }
                        else -> true
                    }
                }

                if (captureDir != null) {
                    Files.createDirectories(captureDir)
                    Files.write(captureDir.resolve("manifest.txt"), manifestLines, StandardCharsets.UTF_8)
                }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
        }
    }
}
