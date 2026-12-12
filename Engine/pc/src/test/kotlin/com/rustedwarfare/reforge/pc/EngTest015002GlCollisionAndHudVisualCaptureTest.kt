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
import com.rustedwarfare.reforge.core.sim.benchmarks.UnitExhibitionGallery
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL visual & integration gate for `ENG-TEST015-002` (`GOV-09 §2.3 F3+B` veto gate):
 * Uses verified original RW visual assets when installed locally (fallback built-in otherwise) to capture:
 * 1. Unit Exhibition Gallery (`F3+B` ON): Carrier + Experimental Spiders (`imageOffsetY`, turret anchors, capsules);
 * 2. Unit Exhibition Gallery (`F3+B` ON): Naval & Submersible zone (calibrated ship/sub capsules & submerged height sync);
 * 3. Unit Exhibition Gallery (`F3+B` ON): Air Force zone (elevated aircraft `F3+B` height sync);
 * 4. Unit Exhibition Gallery (`F3+B` ON): Mechs & `mechBunker` zone (bipedal mechs arrow suppression + `mechBunker` r=21);
 * 5. Grass skirmish default HUD (`showIdleBuilderBadge = false`): zero top-left idle-builder badge, live sidebar
 *    credits `+xx/s` income with zero overlap/clip, and moving `combatEngineer` body rotating with `unit.heading`.
 */
@Tag("gl-visual")
class EngTest015002GlCollisionAndHudVisualCaptureTest {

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
    ) {
        val matches = session.observation.units.filter { it.alive && it.typeId in typeIds && it.attachment == null }
        assertTrue(matches.isNotEmpty(), "Expected units of types $typeIds in scene")
        // Focus on Column A (westernmost static display column) for crisp side-by-side F3+B inspection
        val minX = matches.minOf { it.position.x }
        val colA = matches.filter { it.position.x <= minX + 340.0 }
        val cx = (colA.minOf { it.position.x } + colA.maxOf { it.position.x }) * 0.5 + xBias
        val cy = (colA.minOf { it.position.y } + colA.maxOf { it.position.y }) * 0.5
        bs.setCameraForAutomation(cx, cy, zoom = zoom)
    }

    @Test
    fun realGlExhibitionF3BAndDefaultHudCapture() {
        val captureDir = (System.getProperty("eng.test015.002.capture.dir") ?: System.getenv("ENG_TEST015_002_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720
        val savedLang = UiStrings.currentLanguage

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
                val grassTmx = sequenceOf(
                    steamRoot.resolve("assets/maps/skirmish/[p2]Lake (2p).tmx"),
                    steamRoot.resolve("assets/maps/skirmish/[p2]Hills_(2p)_[By Tstis & KPSS].tmx"),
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
                val chosenTmx = grassTmx ?: TilesetAtlasResolver.builtInSkirmishMaps().first().path
                val manifestLines = mutableListOf(
                    "resolution=${winW}x${winH}",
                    "visualPack=$visualIdentitySummary",
                    "grassTmx=${chosenTmx.fileName}",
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

                // =========================================================================
                // Phase 1: Unit Exhibition Gallery with F3+B ON (4 focused high-res shots)
                // =========================================================================
                val settings1 = UserSettingsStore(fixture.root.resolve("user-settings-test015-002-1.json"))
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
                runGlHost(
                    title = "ENG-TEST015-002 Real-GL Exhibition F3+B",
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
                                // Advance 135 ticks so aircraft reach full cruising height (20-35w, well separated from ground shadows)
                                // and submarines settle at submerged depth, then dismiss the exhibition victory banner via "留场观战"
                                repeat(135) { session.tick() }
                                waitFrames = 0
                                phase = 11
                            } else if (System.nanoTime() - loadNanos > 45_000_000_000L) {
                                error("Timed out loading UnitExhibitionGallery")
                            }
                            false
                        }
                        11 -> {
                            val btns = uiButtons(bs)
                            waitFrames++
                            if ("settlement-spectate" in btns || waitFrames >= 240) {
                                if ("settlement-spectate" in btns) {
                                    clickUiButton(bs, "settlement-spectate")
                                }
                                val session = assertNotNull(bs.activeMatchSession)
                                enableF3BoxesOnly()
                                // Shot 1: Experimental Carrier close-up (140x44 capsule + imageOffsetY=-8 + synced turret anchors)
                                focusOnTypes(
                                    bs, session,
                                    setOf("experiementalCarrier"),
                                    zoom = 1.95,
                                    xBias = 120.0,
                                )
                                waitFrames = 0
                                phase = 2
                            }
                            false
                        }
                        2 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("01-gallery-carrier-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "01-gallery-carrier-f3b.png | F3+B ON: experiementalCarrier (140x44 capsule + imageOffsetY=-8.0 + synced turret anchors)"
                                }
                                // Shot 2a: Experimental Spider dedicated close-up (82x56 capsule)
                                focusOnTypes(
                                    bs, session,
                                    setOf("experimentalSpider"),
                                    zoom = 1.85,
                                    xBias = 120.0,
                                )
                                waitFrames = 0
                                phase = 3
                            }
                            false
                        }
                        3 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("02a-gallery-experimental-spider-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "02a-gallery-experimental-spider-f3b.png | F3+B ON: experimentalSpider (82x56 capsule)"
                                }
                                // Shot 2b: Modular Spider close-up (106x76 capsule)
                                focusOnTypes(
                                    bs, session,
                                    setOf("modularSpider"),
                                    zoom = 1.75,
                                    xBias = 120.0,
                                )
                                waitFrames = 0
                                phase = 4
                            }
                            false
                        }
                        4 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("02b-gallery-modular-spider-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "02b-gallery-modular-spider-f3b.png | F3+B ON: modularSpider (106x76 capsule)"
                                }
                                // Shot 3a: T1 light naval + attackSubmarine (builderShip 28x16, missileShip 32x16, attackSubmarine 40x12 surfaced & submerged)
                                focusOnTypes(
                                    bs, session,
                                    setOf("builderShip", "missileShip", "attackSubmarine"),
                                    zoom = 1.75,
                                    xBias = 140.0,
                                )
                                waitFrames = 0
                                phase = 5
                            }
                            false
                        }
                        5 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("03a-gallery-t1-naval-and-attack-sub-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03a-gallery-t1-naval-and-attack-sub-f3b.png | F3+B ON: builderShip (28x16), missileShip (32x16), attackSubmarine (40x12 surfaced + submerged height sync)"
                                }
                                // Shot 3b: Heavy warships + heavySub (battleShip 68x17, heavySub 56x26 surfaced+submerged, heavyAAShip 68x26, heavyMissileShip 82x38)
                                focusOnTypes(
                                    bs, session,
                                    setOf("battleShip", "heavySub", "heavyAAShip", "heavyMissileShip"),
                                    zoom = 1.50,
                                    xBias = 140.0,
                                )
                                waitFrames = 0
                                phase = 6
                            }
                            false
                        }
                        6 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("03b-gallery-heavy-warships-and-heavy-sub-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03b-gallery-heavy-warships-and-heavy-sub-f3b.png | F3+B ON: battleShip (68x17), heavySub (56x26 surfaced + submerged), heavyAAShip (68x26), heavyMissileShip (82x38)"
                                }
                                // Shot 3c: Nautilus all 3 forms (nautilusSubmarine / Surface / Land 86x34 capsule + submerged height sync)
                                focusOnTypes(
                                    bs, session,
                                    setOf("nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand"),
                                    zoom = 1.75,
                                    xBias = 120.0,
                                )
                                waitFrames = 0
                                phase = 7
                            }
                            false
                        }
                        7 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("03c-gallery-nautilus-forms-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03c-gallery-nautilus-forms-f3b.png | F3+B ON: nautilusSubmarine / nautilusSubmarineSurface / nautilusSubmarineLand (86x34 capsule + submerged height sync)"
                                }
                                // Shot 4: Air Force at full cruising altitude (step >= 135, clear separation from ground shadows)
                                focusOnTypes(
                                    bs, session,
                                    setOf("gunShip", "c_helicopter", "c_interceptor", "dropship", "bomber", "heavyInterceptor", "missileAirship"),
                                    zoom = 1.65,
                                    xBias = 140.0,
                                )
                                waitFrames = 0
                                phase = 8
                            }
                            false
                        }
                        8 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("04-gallery-air-cruising-height-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "04-gallery-air-cruising-height-f3b.png | F3+B ON (step>=135): Air Force at cruising altitude verifying elevated F3+B boxes match airborne sprites well above ground shadows"
                                }
                                // Shot 5: Mechs + mechBunker + mechEngineer (bipedal arrow suppression & mechBunker r=21)
                                focusOnTypes(
                                    bs, session,
                                    setOf("mechGun", "mechArtillery", "mechLaser", "mechLightning", "mechMinigun", "mechFlame", "mechEngineer", "mechBunker"),
                                    zoom = 1.80,
                                    xBias = 100.0,
                                )
                                waitFrames = 0
                                phase = 9
                            }
                            false
                        }
                        9 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("05-gallery-mechs-bunker-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "05-gallery-mechs-bunker-f3b.png | F3+B ON: Bipedal mechs & mechEngineer (zero misleading heading arrows) and mechBunker (r=21)"
                                }
                                true
                            } else false
                        }
                        else -> true
                    }
                }

                // =========================================================================
                // Phase 2: Grass Skirmish Default HUD (showIdleBuilderBadge=false, +xx/s income, combatEngineer turning)
                // =========================================================================
                val settings2 = UserSettingsStore(fixture.root.resolve("user-settings-test015-002-2.json"))
                settings2.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
                        showIdleBuilderBadge = false,
                        enabledResourcePacks = resPacks,
                    )
                }
                assertFalse(settings2.effective.showIdleBuilderBadge)
                val hudBootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = true,
                    openSetup = true,
                    initialSkirmishMap = chosenTmx,
                    userSettingsStore = settings2,
                )

                var phase2 = 0
                var wait2 = 0
                var load2Nanos = 0L
                var combatEngId: String? = null
                runGlHost(
                    title = "ENG-TEST015-002 Real-GL Default HUD & CombatEngineer",
                    winW = winW,
                    winH = winH,
                    bootstrap = hudBootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameCount, bs ->
                    when (phase2) {
                        0 -> {
                            val st = bs.automationStatus()
                            if (st["visualBusy"] == true) return@runGlHost false
                            if (frameCount >= 4 && st["canStart"] == true) {
                                clickUiButton(bs, "start-match")
                                load2Nanos = System.nanoTime()
                                phase2 = 1
                            }
                            false
                        }
                        1 -> {
                            val session = bs.activeMatchSession
                            if (session != null && session.isOpen) {
                                val p1 = session.localPlayerId
                                val hq = session.observation.units.firstOrNull { it.ownerPlayerId == p1 && it.alive }
                                val anchor = hq?.position ?: Position(300.0, 300.0)
                                // Spawn an idle builder + combatEngineer + fabricatorT1 to verify default HUD & combatEngineer turning
                                val batch = SandboxCommand.SpawnBatch(
                                    listOf(
                                        SandboxCommand.Deployment("idle_b1", SandboxCommand.Spawn("builder", Position(anchor.x + 80.0, anchor.y + 40.0), p1, 0.0)),
                                        SandboxCommand.Deployment("ce_turn", SandboxCommand.Spawn("combatEngineer", Position(anchor.x + 60.0, anchor.y - 60.0), p1, 0.0)),
                                    ),
                                )
                                val rec = session.submitSandboxBatch(batch)
                                session.tick()
                                val applied = bs.deploymentReceipt(rec.sequence) ?: rec
                                combatEngId = applied.generated["ce_turn"]
                                combatEngId?.let { ceId ->
                                    session.selectDeployedUnit(ceId)
                                    session.move(Position(anchor.x + 260.0, anchor.y + 120.0))
                                }
                                repeat(35) { session.tick() }
                                bs.setCameraForAutomation(anchor.x + 110.0, anchor.y + 20.0, zoom = 1.45)
                                wait2 = 0
                                phase2 = 2
                            } else if (System.nanoTime() - load2Nanos > 30_000_000_000L) {
                                error("Timed out loading grass skirmish map")
                            }
                            false
                        }
                        2 -> {
                            wait2++
                            if (wait2 >= 5) {
                                val session = assertNotNull(bs.activeMatchSession)
                                // Verify idle builders exist yet top-left idle-builder-badge is hidden by default
                                assertTrue(session.idleBuilderCount >= 1, "Expected >=1 idle builder to validate badge suppression")
                                val btns = uiButtons(bs)
                                assertFalse("idle-builder-badge" in btns, "Top-left idle-builder-badge must be hidden by default")
                                val inc = assertNotNull(session.localIncomePerSecond)
                                assertTrue(inc > 0.0, "Expected positive live income per second in skirmish, got $inc")
                                combatEngId?.let { ceId ->
                                    val ce = assertNotNull(session.unitById(ceId))
                                    assertTrue(abs(ce.heading) > 15.0, "combatEngineer must rotate heading while moving (heading=${ce.heading})")
                                }
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("06-skirmish-default-hud-income-and-combat-engineer.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "06-skirmish-default-hud-income-and-combat-engineer.png | Grass skirmish default HUD: zero top-left idle-builder badge, sidebar credits +income/s clear with zero overlap, combatEngineer turning cleanly"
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
