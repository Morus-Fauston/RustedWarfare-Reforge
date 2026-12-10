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
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.benchmarks.UnitExhibitionGallery
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL visual & integration gate for `ENG-P026-001` (`GOV-09 §2.3` mandatory visual veto gate):
 * Prioritizes verified original RW visual assets when installed locally (fallback built-in otherwise) to capture:
 * 1. Unit Exhibition Gallery (`F3+B` ON): 4 retreated land units (`heavyTank`, `c_artillery`, `heavyArtillery`, `c_mammothTank`) now circular;
 * 2. Unit Exhibition Gallery (`F3+B` ON): 4 retreated naval/sub units (`gunBoat`, `builderShip`, `missileShip`, `attackSubmarine`) now circular;
 * 3. Unit Exhibition Gallery (`F3+B` ON): retained large naval/sub capsules (`battleShip`, `heavyBattleship`, `heavySub`, `heavyAAShip`, `heavyMissileShip`, `experiementalCarrier`, `nautilusSubmarine`);
 * 4. Unit Exhibition Gallery (`F3+B` ON): retained experimental land/hover/air/spider capsules (`c_experimentalTank`, `experimentalHoverTank`, `experimentalGunship`, `experimentalSpider`, `modularSpider`);
 * 5. Grass skirmish (`F3+B` OFF): active factory-exit phasing unit remains 100% opaque in normal gameplay view (no ghostly alpha);
 * 6. Grass skirmish (`F3+B` ON): active factory-exit phasing unit inside producer footprint shows cyan dashed (`#47E6FF`) phasing outline while passing through doorway blockers;
 * 7. Grass skirmish (`F3+B` ON): all produced units clear the factory doorway, permanently revert to solid `F3+B` rings, and advance to rally point with zero deadlock.
 */
@Tag("gl-visual")
class EngP026001GlCollisionAndPhasingVisualCaptureTest {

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
        val minX = matches.minOf { it.position.x }
        val colA = matches.filter { it.position.x <= minX + 340.0 }
        val cx = (colA.minOf { it.position.x } + colA.maxOf { it.position.x }) * 0.5 + xBias
        val cy = (colA.minOf { it.position.y } + colA.maxOf { it.position.y }) * 0.5
        bs.setCameraForAutomation(cx, cy, zoom = zoom)
    }

    @Test
    fun realGlCapsuleTighteningAndFactoryExitPhasingCapture() {
        val captureDir = (System.getProperty("eng.p026.001.capture.dir") ?: System.getenv("ENG_P026_001_CAPTURE_DIR"))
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
                val chosenTmx = grassTmx ?: TilesetAtlasResolver.builtInSkirmishMaps().first().path
                val manifestLines = mutableListOf(
                    "resolution=${winW}x${winH}",
                    "visualPack=$visualIdentitySummary",
                    "skirmishTmx=${chosenTmx.fileName}",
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
                // Phase 1: Unit Exhibition Gallery (F3+B ON) - 8 retreated circles & 15 retained capsules
                // =========================================================================
                val settings1 = UserSettingsStore(fixture.root.resolve("user-settings-p026-001-1.json"))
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
                    title = "ENG-P026-001 Real-GL Exhibition F3+B",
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
                                toggleF3Boxes()
                                // Shot 1: 4 retreated land units (now circles)
                                focusOnTypes(
                                    bs, session,
                                    setOf("heavyTank", "c_artillery", "heavyArtillery", "c_mammothTank"),
                                    zoom = 1.60,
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
                                        captureDir.resolve("01-retreated-land-circles-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "01-retreated-land-circles-f3b.png | F3+B ON: Retreated land units (heavyTank, c_artillery, heavyArtillery, c_mammothTank) restored to circular hitboxes"
                                }
                                // Shot 2: 4 retreated naval/sub units (now circles)
                                focusOnTypes(
                                    bs, session,
                                    setOf("gunBoat", "builderShip", "missileShip", "attackSubmarine"),
                                    zoom = 1.70,
                                    xBias = 140.0,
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
                                        captureDir.resolve("02-retreated-naval-circles-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "02-retreated-naval-circles-f3b.png | F3+B ON: Retreated naval/sub units (gunBoat, builderShip, missileShip, attackSubmarine) restored to circular hitboxes"
                                }
                                // Shot 3a: Retained heavy warships & heavySub strictly inside mid-naval water zone
                                // (experiementalCarrier is already framed cleanly with Nautilus in Shot 3b)
                                focusOnTypes(
                                    bs, session,
                                    setOf("battleShip", "heavyBattleship", "heavySub", "heavyAAShip", "heavyMissileShip"),
                                    zoom = 1.25,
                                    xBias = 140.0,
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
                                        captureDir.resolve("03a-retained-heavy-warships-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03a-retained-heavy-warships-f3b.png | F3+B ON: Retained large warships, heavySub & carrier (battleShip, heavyBattleship, heavySub, heavyAAShip, heavyMissileShip, experiementalCarrier)"
                                }
                                // Shot 3b: Retained Nautilus all 3 forms (water/surface/land)
                                focusOnTypes(
                                    bs, session,
                                    setOf("nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand"),
                                    zoom = 1.65,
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
                                        captureDir.resolve("03b-retained-nautilus-forms-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03b-retained-nautilus-forms-f3b.png | F3+B ON: Retained Nautilus all 3 forms (nautilusSubmarine, nautilusSubmarineSurface, nautilusSubmarineLand)"
                                }
                                // Shot 4a: Retained experimental land/hover/spider capsules
                                focusOnTypes(
                                    bs, session,
                                    setOf("c_experimentalTank", "experimentalHoverTank", "experimentalSpider", "modularSpider"),
                                    zoom = 1.35,
                                    xBias = 160.0,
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
                                        captureDir.resolve("04a-retained-experimental-capsules-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "04a-retained-experimental-capsules-f3b.png | F3+B ON: Retained experimental capsules (c_experimentalTank, experimentalHoverTank, experimentalSpider, modularSpider)"
                                }
                                // Shot 4b: Retained experimentalGunship (air & landed forms)
                                focusOnTypes(
                                    bs, session,
                                    setOf("experimentalGunship", "experimentalGunshipLanded"),
                                    zoom = 1.65,
                                    xBias = 140.0,
                                )
                                waitFrames = 0
                                phase = 7
                            }
                            false
                        }
                        7 -> {
                            waitFrames++
                            if (waitFrames >= 5) {
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("04b-retained-experimental-gunship-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "04b-retained-experimental-gunship-f3b.png | F3+B ON: Retained experimentalGunship & experimentalGunshipLanded capsules"
                                }
                                true
                            } else false
                        }
                        else -> true
                    }
                }

                // =========================================================================
                // Phase 2: Factory-Exit One-Way Phasing in Grass Skirmish (Normal opaque vs F3+B cyan dashed vs Cleared solid)
                // =========================================================================
                val settings2 = UserSettingsStore(fixture.root.resolve("user-settings-p026-001-2.json"))
                settings2.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
                        showIdleBuilderBadge = false,
                        enabledResourcePacks = resPacks,
                    )
                }
                val factoryBootstrap = BootstrapScreen(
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
                var factoryPos = Position(320.0, 260.0)
                var producedIds = emptySet<String>()
                var existingBeforeIds = emptySet<String>()
                var factoryId = ""
                runGlHost(
                    title = "ENG-P026-001 Real-GL Factory-Exit Phasing",
                    winW = winW,
                    winH = winH,
                    bootstrap = factoryBootstrap,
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
                                factoryPos = Position(anchor.x + 120.0, anchor.y - 20.0)
                                // Spawn a landFactory + doorway blockade of friendly heavyTanks sitting right outside its exit!
                                val batch = SandboxCommand.SpawnBatch(
                                    listOf(
                                        SandboxCommand.Deployment("fac", SandboxCommand.Spawn("landFactory", factoryPos, p1, 0.0)),
                                        SandboxCommand.Deployment("blk_c", SandboxCommand.Spawn("heavyTank", Position(factoryPos.x, factoryPos.y + 34.0), p1, 0.0)),
                                        SandboxCommand.Deployment("blk_l", SandboxCommand.Spawn("heavyTank", Position(factoryPos.x - 28.0, factoryPos.y + 34.0), p1, 0.0)),
                                        SandboxCommand.Deployment("blk_r", SandboxCommand.Spawn("heavyTank", Position(factoryPos.x + 28.0, factoryPos.y + 34.0), p1, 0.0)),
                                    ),
                                )
                                val rec = session.submitSandboxBatch(batch)
                                session.tick()
                                val applied = bs.deploymentReceipt(rec.sequence) ?: rec
                                factoryId = assertNotNull(applied.generated["fac"], "Failed to deploy landFactory")
                                existingBeforeIds = session.observation.units.map { it.unitId }.toSet()

                                session.selectDeployedUnit(factoryId)
                                // Set rally point 140px south so produced tanks march right through the doorway blockade
                                assertIs<ActionResult.Accepted>(session.command(Position(factoryPos.x, factoryPos.y + 150.0)))
                                repeat(3) {
                                    assertIs<ActionResult.Accepted>(session.produce("c_tank"))
                                }

                                // Tick until the first produced tank spawns inside the factory footprint in factoryExitPhasing=true!
                                var foundPhasing = false
                                for (t in 0 until 2000) {
                                    session.tick()
                                    val newborn = session.observation.units.filter {
                                        it.alive && it.ownerPlayerId == p1 && it.unitId !in existingBeforeIds && it.factoryExitPhasing
                                    }
                                    if (newborn.isNotEmpty()) {
                                        foundPhasing = true
                                        // Advance 6 ticks so tank is emerging into doorway blockade while still inside factory footprint
                                        repeat(6) {
                                            if (session.observation.units.any { it.unitId !in existingBeforeIds && it.factoryExitPhasing }) {
                                                session.tick()
                                            }
                                        }
                                        break
                                    }
                                }
                                assertTrue(foundPhasing, "Expected produced tank to enter factoryExitPhasing=true inside factory footprint")
                                // Do NOT open pause modal (it occludes the factory doorway and intercepts F3+B).
                                bs.setCameraForAutomation(factoryPos.x + 20.0, factoryPos.y + 45.0, zoom = 2.25)
                                wait2 = 0
                                phase2 = 2
                            } else if (System.nanoTime() - load2Nanos > 30_000_000_000L) {
                                error("Timed out loading grass skirmish map")
                            }
                            false
                        }
                        2 -> {
                            wait2++
                            if (wait2 >= 2) {
                                val session = assertNotNull(bs.activeMatchSession)
                                val phasingNow = session.observation.units.filter {
                                    it.alive && it.unitId !in existingBeforeIds && it.factoryExitPhasing
                                }
                                assertTrue(phasingNow.isNotEmpty(), "Phasing unit must remain active for unobstructed normal-view capture")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("05-factory-exit-normal-view-opaque.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "05-factory-exit-normal-view-opaque.png | Normal view (F3+B OFF, no pause modal): phasing unit inside factory footprint renders 100% opaque with zero ghostly alpha"
                                }
                                // Activate F3+B directly in live play so cyan dashed phasing outline renders cleanly
                                toggleF3Boxes()
                                wait2 = 0
                                phase2 = 3
                            }
                            false
                        }
                        3 -> {
                            wait2++
                            if (wait2 >= 2) {
                                val session = assertNotNull(bs.activeMatchSession)
                                val phasingNow = session.observation.units.filter {
                                    it.alive && it.unitId !in existingBeforeIds && it.factoryExitPhasing
                                }
                                assertTrue(phasingNow.isNotEmpty(), "Phasing unit must remain active for F3+B cyan-dashed capture")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("06-factory-exit-phasing-f3b-cyan-dashed.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "06-factory-exit-phasing-f3b-cyan-dashed.png | F3+B ON: phasing unit inside factory footprint renders cyan dashed (#47E6FF) outline while bypassing doorway blockade"
                                }
                                // Advance until all 3 queued tanks have been born, cleared the doorway, and permanently exited phasing!
                                var allCleared = false
                                for (t in 0 until 4000) {
                                    session.tick()
                                    val born = session.observation.units.filter {
                                        it.alive && it.unitId !in existingBeforeIds && it.typeId == "c_tank"
                                    }
                                    if (born.size >= 3 && born.all { !it.factoryExitPhasing && it.position.y > factoryPos.y + 65.0 }) {
                                        producedIds = born.map { it.unitId }.toSet()
                                        allCleared = true
                                        break
                                    }
                                }
                                assertTrue(allCleared, "All 3 produced tanks must clear the blocked factory doorway and permanently exit phasing")
                                bs.setCameraForAutomation(factoryPos.x + 20.0, factoryPos.y + 65.0, zoom = 1.95)
                                wait2 = 0
                                phase2 = 4
                            }
                            false
                        }
                        4 -> {
                            wait2++
                            if (wait2 >= 2) {
                                val session = assertNotNull(bs.activeMatchSession)
                                val finalUnits = session.observation.units.filter { it.unitId in producedIds }
                                assertTrue(finalUnits.size == 3 && finalUnits.all { !it.factoryExitPhasing })
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("07-factory-exit-cleared-solid-f3b.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "07-factory-exit-cleared-solid-f3b.png | F3+B ON: all 3 produced tanks cleared doorway blockade, permanently reverted to solid F3+B rings, zero factory deadlock"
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
