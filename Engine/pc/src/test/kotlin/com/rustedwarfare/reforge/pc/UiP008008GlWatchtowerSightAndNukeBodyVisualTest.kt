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
import com.rustedwarfare.reforge.core.sim.ProjectileAppearance
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.math.hypot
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
 * True-OpenGL 3-state visual verification gate for `UI-P008-008` (`v0.8.61`):
 * 1. `01_outpost_under_construction_15tile_sight.png`: `outpostT1` under construction (`constructionProgress < 1f`)
 *    capping fog vision to 15 tiles (distant enemy units at ~23 tiles remain hidden in fog).
 * 2. `02_outpost_completed_34tile_sight.png`: Same framing immediately after `outpostT1` finishes (`constructionProgress == 1f`),
 *    opening full 34-tile sight and revealing distant enemy units.
 * 3. `03_nuclear_missile_in_flight_body_and_flame.png`: Close-up of a live cruising nuclear ICBM (`height == 110`)
 *    over fog & battlefield showing crisp solid multi-stage metallic body, crimson hazard bands, swept fins,
 *    pulsing fiery exhaust plume, ground shadow ellipse, and smoke trail behind it.
 */
@Tag("gl-visual")
class UiP008008GlWatchtowerSightAndNukeBodyVisualTest {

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
    fun realGlWatchtowerSightCapAndNuclearMissileInFlightBodyVisualGate() {
        assertEquals("v0.9.29", ReforgeVersion.DISPLAY_VERSION)
        val captureDir = (System.getProperty("ui.p008.008.capture.dir") ?: System.getenv("UI_P008_008_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = 1280
        val winH = 720

        ResourceImagePackApplicationFixture().use { fixture ->
            val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
            val steamTmx = steamRoot.resolve("assets/maps/skirmish/[z;p10]Two Sides Remake (10p).tmx")
            val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(steamTmx)

            val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                .map { it.toAbsolutePath().normalize() }
                .first {
                    Files.isRegularFile(
                        it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
                    )
                }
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

            val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings.json"))
            settingsStore.update {
                it.copy(
                    language = UiLanguage.ZH,
                    inputControlMode = InputControlMode.FORCE_DESKTOP,
                    fogEffectMode = FogEffectMode.DYNAMIC_MIST,
                    healthBarDisplayMode = HealthBarDisplayMode.ON_DEMAND,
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
                openSetup = true,
                initialSkirmishMap = chosenTmx,
                userSettingsStore = settingsStore,
            )

            val failure = AtomicReference<Throwable?>(null)
            val savedLang = UiStrings.currentLanguage
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("UI-P008-008 Watchtower Sight & Nuclear Missile Real-GL Gate")
                setWindowedMode(winW, winH)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
                PcWindowIcons.applyTo(this)
            }

            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private var phase = 0
                    private var waitFrames = 0
                    private var startedNanos = 0L
                    private var outpostSite = Position(500.0, 500.0)
                    private var enemyAnchor = Position(960.0, 500.0)
                    private var siloSite = Position(420.0, 420.0)
                    private var outpostId: String? = null
                    private var enemyMarkerPos = Position(960.0, 500.0)
                    private var nukeTargetPos = Position(1800.0, 1400.0)
                    private var nukeTrailFrames = 0
                    private var knownIds = emptySet<String>()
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
                        startedNanos = System.nanoTime()
                        bootstrap.create()
                        bootstrap.resize(winW, winH)
                    }

                    override fun resize(width: Int, height: Int) {
                        bootstrap.resize(width, height)
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            if (System.nanoTime() - startedNanos > 90_000_000_000L) {
                                error("UI-P008-008 visual capture timed out at phase $phase")
                            }
                            if (waitFrames > 0) {
                                waitFrames--
                                return
                            }
                            val st = bootstrap.automationStatus()
                            @Suppress("UNCHECKED_CAST")
                            val uiButtons = st["uiButtons"] as Map<String, Map<String, Int>>
                            when (phase) {
                                0 -> {
                                    if (st["visualBusy"] == true) return
                                    if ("skirmish-setup" in uiButtons) {
                                        clickUiButton(bootstrap, "skirmish-setup")
                                        phase = 1
                                        waitFrames = 5
                                    } else if ("start-match" in uiButtons && st["canStart"] == true) {
                                        phase = 1
                                    }
                                }
                                1 -> {
                                    if (st["visualBusy"] == true || st["canStart"] != true) return
                                    clickUiButton(bootstrap, "start-match")
                                    phase = 2
                                    waitFrames = 10
                                }
                                2 -> {
                                    if (st["hasSession"] != true || st["loading"] == true) return
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val p1Units = session.observation.units.filter { it.alive && it.ownerPlayerId == session.localPlayerId }
                                    val cc = p1Units.firstOrNull { it.typeId == "commandCenter" } ?: p1Units.first()

                                    @Suppress("UNCHECKED_CAST")
                                    val anchors = (st["passableLandAnchors"] as? List<Map<String, Double>>).orEmpty()
                                        .map { Position(it.getValue("x"), it.getValue("y")) }

                                    // Pick an outpost site + enemy site strictly from guaranteed passableLandAnchors so every spawn succeeds:
                                    // - outpostSite >= 480px from CC (so CC's 20-tile/400px vision doesn't cover outpost's far side)
                                    // - enemyAnchor in 380..580px (19..29 tiles) from outpostSite (outside 15-tile cap, inside 34-tile sight)
                                    //   and > 440px from CC (outside CC's 20-tile sight)
                                    var pickedPair: Pair<Position, Position>? = null
                                    val farFromCc = anchors.filter { hypot(it.x - cc.position.x, it.y - cc.position.y) in 460.0..1400.0 }
                                    for (opCandidate in farFromCc) {
                                        val enCandidate = anchors.firstOrNull { pt ->
                                            val dOut = hypot(pt.x - opCandidate.x, pt.y - opCandidate.y)
                                            val dCc = hypot(pt.x - cc.position.x, pt.y - cc.position.y)
                                            dOut in 380.0..580.0 && dCc > 440.0
                                        }
                                        if (enCandidate != null) {
                                            pickedPair = opCandidate to enCandidate
                                            break
                                        }
                                    }
                                    val (opPos, enPos) = checkNotNull(pickedPair) {
                                        "Could not find passable outpost/enemy anchor pair from ${anchors.size} anchors"
                                    }
                                    outpostSite = opPos
                                    enemyAnchor = enPos
                                    enemyMarkerPos = enemyAnchor
                                    siloSite = anchors
                                        .filter { hypot(it.x - cc.position.x, it.y - cc.position.y) in 100.0..280.0 }
                                        .minByOrNull { hypot(it.x - cc.position.x, it.y - cc.position.y) }
                                        ?: Position(cc.position.x + 120.0, cc.position.y)
                                    nukeTargetPos = anchors.maxByOrNull { hypot(it.x - siloSite.x, it.y - siloSite.y) }
                                        ?: Position(siloSite.x + 1200.0, siloSite.y + 800.0)

                                    session.submitSandboxCommand("/credits p1 +80000")
                                    knownIds = session.observation.units.map { it.unitId }.toSet()
                                    // Spawn stationary enemy building at enemyAnchor (outside 15-tile cap, inside 34-tile completed outpost sight)
                                    val rEnemy = session.submitSandboxCommand("/spawn c_turret_t1 ${enemyAnchor.x.toInt()} ${enemyAnchor.y.toInt()} p2")
                                    assertTrue(
                                        rEnemy.status != com.rustedwarfare.reforge.core.sim.SandboxCommandStatus.REJECTED,
                                        "Failed to spawn enemy turret at $enemyAnchor: $rEnemy",
                                    )
                                    val rEng = session.submitSandboxCommand("/spawn combatEngineer ${(outpostSite.x - 36.0).toInt()} ${outpostSite.y.toInt()} p1")
                                    assertTrue(
                                        rEng.status != com.rustedwarfare.reforge.core.sim.SandboxCommandStatus.REJECTED,
                                        "Failed to spawn combatEngineer near $outpostSite: $rEng",
                                    )
                                    repeat(4) { session.tick() }

                                    val eng = session.observation.units.firstOrNull {
                                        it.alive && it.ownerPlayerId == "p1" && it.typeId == "combatEngineer" && it.unitId !in knownIds
                                    } ?: error("Failed to spawn combatEngineer near outpostSite")

                                    session.select(eng.position, SelectionMode.REPLACE)
                                    session.build("outpostT1", outpostSite, append = false, clearSelectionOnSingle = true)
                                    session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)

                                    // Advance until outpostT1 foundation is placed (~15-30% progress, clearly under construction)
                                    for (step in 0 until 260) {
                                        session.tick()
                                        val op = session.observation.units.firstOrNull {
                                            it.alive && it.ownerPlayerId == "p1" && it.typeId == "outpostT1"
                                        }
                                        if (op != null && op.constructionProgress >= 0.08f && op.constructionProgress < 0.7f) {
                                            outpostId = op.unitId
                                            break
                                        }
                                    }
                                    val curOp = session.observation.units.firstOrNull { it.unitId == outpostId }
                                        ?: error("outpostT1 foundation did not appear")
                                    assertTrue(curOp.constructionProgress < 1f, "Expected outpostT1 still under construction")
                                    val enemyVisibleEarly = session.observation.units.any {
                                        it.alive && it.ownerPlayerId == "p2" && hypot(it.position.x - enemyMarkerPos.x, it.position.y - enemyMarkerPos.y) < 120.0
                                    }
                                    assertFalse(enemyVisibleEarly, "Under-construction outpostT1 must NOT reveal distant enemy at ~23 tiles")

                                    val midX = outpostSite.x * 0.52 + enemyAnchor.x * 0.48
                                    val midY = outpostSite.y * 0.52 + enemyAnchor.y * 0.48
                                    bootstrap.setCameraForAutomation(midX, midY, zoom = 0.72)
                                    phase = 3
                                    waitFrames = 5
                                }
                                3 -> {
                                    captureIfEnabled(
                                        "01_outpost_under_construction_15tile_sight.png",
                                        "outpostT1 under construction (progress < 1.0): sight capped at 15 tiles, distant p2 landFactory hidden in fog | $visualIdentitySummary",
                                    )
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    var completed = false
                                    for (i in 0 until 2600) {
                                        session.tick()
                                        val cur = session.observation.units.firstOrNull { it.unitId == outpostId }
                                        if (cur != null && cur.constructionProgress >= 1f) {
                                            completed = true
                                            break
                                        }
                                    }
                                    assertTrue(completed, "outpostT1 did not finish construction")
                                    val enemyVisibleAfter = session.observation.units.any {
                                        it.alive && it.ownerPlayerId == "p2" && hypot(it.position.x - enemyMarkerPos.x, it.position.y - enemyMarkerPos.y) < 160.0
                                    }
                                    assertTrue(enemyVisibleAfter, "Completed outpostT1 must reveal distant enemy at ~23 tiles via 34-tile sight")
                                    phase = 4
                                    waitFrames = 5
                                }
                                4 -> {
                                    captureIfEnabled(
                                        "02_outpost_completed_34tile_sight.png",
                                        "outpostT1 completed (progress = 1.0): full 34-tile sight opens immediately and reveals distant p2 landFactory | $visualIdentitySummary",
                                    )
                                    // Now spawn a nuclear silo, build a warhead, launch toward distant target, and capture cruising ICBM!
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val beforeSilo = session.observation.units.map { it.unitId }.toSet()
                                    session.submitSandboxCommand("/spawn nukeLauncherC ${siloSite.x.toInt()} ${siloSite.y.toInt()} p1")
                                    repeat(4) { session.tick() }
                                    val silo = session.observation.units.firstOrNull {
                                        it.alive && it.ownerPlayerId == "p1" && it.typeId == "nukeLauncherC" && it.unitId !in beforeSilo
                                    } ?: error("Failed to spawn nukeLauncherC")

                                    session.select(silo.position, SelectionMode.REPLACE)
                                    val buildRes = session.unitAction("buildNuke")
                                    assertNotNull(buildRes, "Expected buildNuke action accepted")
                                    var ready = false
                                    for (i in 0 until 3600) {
                                        session.tick()
                                        val curSilo = session.observation.units.firstOrNull { it.unitId == silo.unitId }
                                        if ((curSilo?.unitActions?.stockpile ?: 0) >= 1) {
                                            ready = true
                                            break
                                        }
                                    }
                                    assertTrue(ready, "Nuclear silo failed to finish crafting 1 warhead")

                                    // Launch toward farthest passable anchor so missile cruises cleanly across map
                                    session.select(silo.position, SelectionMode.REPLACE)
                                    val launchRes = session.unitAction("launchNuke", target = nukeTargetPos)
                                    assertNotNull(launchRes, "Expected launchNuke action accepted")
                                    session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)

                                    // Advance until nuclear missile has launched and reached cruise altitude (110)
                                    var cruisingNuke: com.rustedwarfare.reforge.core.sim.VisibleProjectile? = null
                                    for (i in 0 until 520) {
                                        session.tick()
                                        val shot = session.observation.projectiles.firstOrNull {
                                            it.appearance == ProjectileAppearance.NUCLEAR && it.areaRadius == null
                                        }
                                        if (shot != null && shot.height >= 105.0 && hypot(shot.position.x - silo.position.x, shot.position.y - silo.position.y) >= 120.0) {
                                            cruisingNuke = shot
                                            break
                                        }
                                    }
                                    val nuke = assertNotNull(cruisingNuke, "Expected cruising nuclear missile projectile in flight")
                                    bootstrap.setCameraForAutomation(nuke.position.x, nuke.position.y - nuke.height * 0.45, zoom = 1.55)
                                    nukeTrailFrames = 0
                                    phase = 5
                                    waitFrames = 0
                                }
                                5 -> {
                                    // Pump 12 real render frames with 4 sim ticks each so NuclearPresentation emits smoke trail behind missile
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    repeat(4) { session.tick() }
                                    val shot = session.observation.projectiles.firstOrNull {
                                        it.appearance == ProjectileAppearance.NUCLEAR && it.areaRadius == null
                                    }
                                    val nuke = assertNotNull(shot, "Nuclear missile disappeared during cruise trail capture")
                                    bootstrap.setCameraForAutomation(nuke.position.x, nuke.position.y - nuke.height * 0.55, zoom = 1.65)
                                    nukeTrailFrames++
                                    if (nukeTrailFrames >= 12) {
                                        phase = 6
                                        waitFrames = 1
                                    }
                                }
                                6 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val shot = session.observation.projectiles.firstOrNull {
                                        it.appearance == ProjectileAppearance.NUCLEAR && it.areaRadius == null
                                    }
                                    val nuke = assertNotNull(shot, "Nuclear missile missing at capture frame")
                                    println("CAPTURED_NUKE pos=${nuke.position} height=${nuke.height} heading=${nuke.heading} appearance=${nuke.appearance}")
                                    captureIfEnabled(
                                        "03_nuclear_missile_in_flight_body_and_flame.png",
                                        "Cruising nuclear ICBM in flight (height=${nuke.height.toInt()}, heading=${nuke.heading.toInt()}) with solid metallic body, crimson bands, swept fins, fiery exhaust plume, ground shadow & smoke trail | $visualIdentitySummary",
                                    )
                                    if (captureDir != null) {
                                        Files.createDirectories(captureDir)
                                        Files.writeString(
                                            captureDir.resolve("manifest.txt"),
                                            manifestLines.joinToString("\n") + "\n",
                                            StandardCharsets.UTF_8,
                                        )
                                    }
                                    Gdx.app.exit()
                                }
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        bootstrap.dispose()
                        UiStrings.currentLanguage = savedLang
                    }
                },
                config,
            )

            failure.get()?.let { throw AssertionError("UI-P008-008 visual gate failed: ${it.message}", it) }
        }
    }
}
