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
import org.junit.jupiter.api.Tag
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
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * True-OpenGL 5-state visual verification capture for `UI-P008-005` (`v0.8.58`):
 * 1. `01_fog_dynamic_mist_default.png`: Classic fog (`MEMORY`) with default `DYNAMIC_MIST`
 *    (feathered bilinear boundary, drifting mist in explored/unexplored zones, zero occlusion on visible units).
 * 2. `02_fog_smooth_feather_mode.png`: Same exact framing switched to `SMOOTH` bilinear fallback.
 * 3. `03_engineering_three_color_beams_sparks.png`: Zoomed close-up of simultaneous BUILD (emerald/cyan-green +
 *    construction scanline), REPAIR (sky blue), and RECLAIM (forge rust orange `#DC5A22`) composite beams & sparks.
 * 4. `04_fog_building_ghost_cold_grey.png`: Explored gray fog showing cold-grey monochrome enemy building
 *    silhouettes with zero faction color, zero health/progress bars, zero shadows, and verified unselectability.
 * 5. `05_settings_video_fog_effect_option.png`: Settings -> VIDEO panel displaying `迷雾效果：动态薄雾 / 平滑羽化`.
 */
@Tag("gl-visual")
class UiP008005GlFogBeamsAndGhostVisualTest {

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
    fun realGlDualModeFogThreeColorBeamsAndGhostVisualCapture() {
        assertEquals("v0.9.29", ReforgeVersion.DISPLAY_VERSION)
        val captureDir = (System.getProperty("ui.p008.005.capture.dir") ?: System.getenv("UI_P008_005_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = (System.getProperty("ui.p008.capture.width") ?: System.getenv("UI_P008_CAPTURE_WIDTH"))?.toIntOrNull() ?: 1280
        val winH = (System.getProperty("ui.p008.capture.height") ?: System.getenv("UI_P008_CAPTURE_HEIGHT"))?.toIntOrNull() ?: 720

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
                openSetup = false,
                initialSkirmishMap = chosenTmx,
                userSettingsStore = settingsStore,
            )

            val failure = AtomicReference<Throwable?>(null)
            val savedLang = UiStrings.currentLanguage
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("UI-P008-005 Fog Beams Ghost Real-GL Visual Gate")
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
                    private var startedNanos = 0L
                    private var targetStepIndex = -1L
                    private var loadStartedNanos = 0L
                    private var ccWorld = Position(400.0, 400.0)
                    private var ghostPosA = Position(740.0, 400.0)
                    private var ghostPosB = Position(810.0, 460.0)
                    private var factoryTypeId: String = "c_turret_t1"
                    private var turretTypeId: String = "c_turret_t1"
                    private var scoutPos = Position(700.0, 400.0)
                    private var scoutUnitId: String? = null
                    private var builderBuildPos = Position(300.0, 460.0)
                    private var builderRepairPos = Position(410.0, 460.0)
                    private var builderReclaimPos = Position(520.0, 460.0)
                    private var buildSitePos = Position(300.0, 400.0)
                    private var repairTargetPos = Position(410.0, 400.0)
                    private var reclaimTargetPos = Position(520.0, 400.0)
                    private var repairTargetId: String? = null
                    private var reclaimTargetId: String? = null
                    private var builderBuildId: String? = null
                    private var builderRepairId: String? = null
                    private var builderReclaimId: String? = null
                    private var knownUnitIdsBeforeFx: Set<String> = emptySet()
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

                    private fun worldToScreen(wx: Double, wy: Double): Pair<Int, Int> {
                        @Suppress("UNCHECKED_CAST")
                        val w2s = bootstrap.automationStatus()["worldToScreen"] as Map<String, Double>
                        val sx = kotlin.math.round(w2s.getValue("offsetX") + wx * w2s.getValue("scaleX")).toInt()
                        val sy = kotlin.math.round(w2s.getValue("offsetY") + wy * w2s.getValue("scaleY")).toInt()
                        return sx to sy
                    }

                    override fun create() {
                        startedNanos = System.nanoTime()
                        bootstrap.create()
                    }

                    override fun resize(width: Int, height: Int) {
                        bootstrap.resize(width, height)
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            if (System.nanoTime() - startedNanos > 90_000_000_000L) {
                                val stDbg = bootstrap.automationStatus()
                                throw AssertionError("Visual capture timed out at phase $phase (status=$stDbg)")
                            }
                            if (waitFrames > 0) {
                                waitFrames--
                                return
                            }
                            if (targetStepIndex >= 0L) {
                                val curStep = bootstrap.activeMatchSession?.observation?.stepIndex ?: -1L
                                if (curStep < targetStepIndex) return
                                targetStepIndex = -1L
                            }
                            val st = bootstrap.automationStatus()
                            @Suppress("UNCHECKED_CAST")
                            val uiButtons = st["uiButtons"] as Map<String, Map<String, Int>>
                            when (phase) {
                                0 -> {
                                    // Open Settings from Main Menu -> verify VIDEO Fog Effect control
                                    if ("main-menu-settings" in uiButtons) {
                                        clickUiButton(bootstrap, "main-menu-settings")
                                        phase = 1
                                        waitFrames = 5
                                    }
                                }
                                1 -> {
                                    if ("settings-nav-video" in uiButtons) {
                                        clickUiButton(bootstrap, "settings-nav-video")
                                        phase = 2
                                        waitFrames = 6
                                    }
                                }
                                2 -> {
                                    assertTrue(
                                        "settings-fog-effect" in uiButtons,
                                        "Settings VIDEO must expose settings-fog-effect control: ${uiButtons.keys}",
                                    )
                                    captureIfEnabled(
                                        "05_settings_video_fog_effect_option.png",
                                        "Settings VIDEO page showing 迷雾效果 (动态薄雾 / 平滑羽化) with zero overlap | $visualIdentitySummary",
                                    )
                                    // Navigate back to Main Menu -> Skirmish Lobby
                                    Gdx.input.inputProcessor.keyDown(Input.Keys.ESCAPE)
                                    phase = 3
                                    waitFrames = 6
                                }
                                3 -> {
                                    if ("skirmish-setup" in uiButtons) {
                                        clickUiButton(bootstrap, "skirmish-setup")
                                        phase = 4
                                        waitFrames = 6
                                    }
                                }
                                4 -> {
                                    if ("start-match" in uiButtons) {
                                        clickUiButton(bootstrap, "start-match")
                                        loadStartedNanos = System.nanoTime()
                                        phase = 5
                                        waitFrames = 4
                                    }
                                }
                                5 -> {
                                    if (st["hasSession"] == true && st["loading"] == false) {
                                        val session = checkNotNull(bootstrap.activeMatchSession)
                                        assertEquals(
                                            SandboxMode.MEMORY,
                                            session.options.mode,
                                            "Default skirmish lobby must enter classic MEMORY fog mode",
                                        )
                                        val p1Units = session.observation.units.filter { it.alive && it.ownerPlayerId == session.localPlayerId }
                                        val cc = p1Units.firstOrNull { it.typeId == "commandCenter" } ?: p1Units.first()
                                        ccWorld = cc.position
                                        val buildCatalog = session.globalConstructionActions.map { it.typeId }
                                        factoryTypeId = buildCatalog.firstOrNull { it.contains("factory", ignoreCase = true) || it.contains("land", ignoreCase = true) }
                                            ?: buildCatalog.firstOrNull { it == "c_turret_t1" }
                                            ?: buildCatalog.first()
                                        turretTypeId = buildCatalog.firstOrNull { it.contains("turret", ignoreCase = true) }
                                            ?: factoryTypeId

                                        @Suppress("UNCHECKED_CAST")
                                        val anchors = (st["passableLandAnchors"] as? List<Map<String, Double>>).orEmpty()
                                            .map { Position(it.getValue("x"), it.getValue("y")) }
                                        // Pick a guaranteed passable land anchor well outside p1 sight range (e.g. ~520..900px away)
                                        val farAnchor = anchors
                                            .filter { kotlin.math.hypot(it.x - ccWorld.x, it.y - ccWorld.y) in 460.0..950.0 }
                                            .minByOrNull { kotlin.math.hypot(it.x - ccWorld.x, it.y - ccWorld.y) }
                                            ?: anchors.maxByOrNull { kotlin.math.hypot(it.x - ccWorld.x, it.y - ccWorld.y) }
                                            ?: Position(ccWorld.x, (ccWorld.y - 520.0).coerceAtLeast(160.0))

                                        ghostPosA = farAnchor
                                        ghostPosB = Position(farAnchor.x + 68.0, farAnchor.y + 42.0)
                                        scoutPos = Position(farAnchor.x - 40.0, farAnchor.y + 20.0)

                                        val rCredits = session.submitSandboxCommand("/credits p1 +25000")
                                        val rBldA = session.submitSandboxCommand("/spawn $factoryTypeId ${ghostPosA.x.toInt()} ${ghostPosA.y.toInt()} p2")
                                        val rBldB = session.submitSandboxCommand("/spawn $turretTypeId ${ghostPosB.x.toInt()} ${ghostPosB.y.toInt()} p2")
                                        val rScout = session.submitSandboxCommand("/spawn builder ${scoutPos.x.toInt()} ${scoutPos.y.toInt()} p1")
                                        assertTrue(
                                            rScout.status != com.rustedwarfare.reforge.core.sim.SandboxCommandStatus.REJECTED,
                                            "Failed to queue scout spawn: $rScout (credits=$rCredits, bldA=$rBldA, bldB=$rBldB)",
                                        )
                                        // Frame camera between CC and explored frontier so visible base + explored fog + unexplored fog all show!
                                        val midX = ccWorld.x * 0.62 + farAnchor.x * 0.38
                                        val midY = ccWorld.y * 0.62 + farAnchor.y * 0.38
                                        bootstrap.setCameraForAutomation(midX, midY, zoom = 0.85)
                                        targetStepIndex = session.observation.stepIndex + 6L
                                        phase = 6
                                        waitFrames = 8
                                    } else if (System.nanoTime() - loadStartedNanos > 60_000_000_000L) {
                                        error("Timed out waiting for skirmish session to load")
                                    }
                                }
                                6 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val scout = session.observation.units.firstOrNull { u ->
                                        u.alive && u.ownerPlayerId == "p1" && u.typeId == "builder" &&
                                            kotlin.math.hypot(u.position.x - scoutPos.x, u.position.y - scoutPos.y) < 160.0
                                    }
                                    if (scout == null) return
                                    scoutUnitId = scout.unitId
                                    val seesEnemy = session.observation.units.any { u ->
                                        u.ownerPlayerId == "p2" &&
                                            kotlin.math.hypot(u.position.x - ghostPosA.x, u.position.y - ghostPosA.y) < 180.0
                                    }
                                    if (!seesEnemy) return
                                    session.submitSandboxCommand("/destroy ${scout.unitId}")
                                    targetStepIndex = session.observation.stepIndex + 5L
                                    phase = 7
                                    waitFrames = 10
                                }
                                7 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    if (session.observation.fogBuildingGhosts.isEmpty()) return
                                    // State 1: Dynamic Mist (default)
                                    captureIfEnabled(
                                        "01_fog_dynamic_mist_default.png",
                                        "Default DYNAMIC_MIST fog (feathered bilinear edge, drifting mist, zero visible occlusion) | $visualIdentitySummary",
                                    )
                                    settingsStore.update { it.copy(fogEffectMode = FogEffectMode.SMOOTH) }
                                    phase = 8
                                    waitFrames = 8
                                }
                                8 -> {
                                    // State 2: SMOOTH bilinear fallback at exact same camera framing
                                    captureIfEnabled(
                                        "02_fog_smooth_feather_mode.png",
                                        "SMOOTH bilinear fog mode at identical camera & fog mask | $visualIdentitySummary",
                                    )
                                    // Restore DYNAMIC_MIST and zoom tightly onto cold-grey enemy building ghosts in explored fog
                                    settingsStore.update { it.copy(fogEffectMode = FogEffectMode.DYNAMIC_MIST) }
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val ghostA = session.observation.fogBuildingGhosts.first()
                                    bootstrap.setCameraForAutomation(ghostA.position.x + 25.0, ghostA.position.y + 20.0, zoom = 1.6)
                                    phase = 9
                                    waitFrames = 12
                                }
                                9 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val ghostA = session.observation.fogBuildingGhosts.first()
                                    session.select(ghostA.position, SelectionMode.REPLACE)
                                    assertTrue(session.selectedIds.isEmpty(), "Clicking fog building ghost must keep selection empty")
                                    val (gx, gy) = worldToScreen(ghostA.position.x, ghostA.position.y)
                                    Gdx.input.inputProcessor.touchDown(gx, gy, 0, Input.Buttons.LEFT)
                                    Gdx.input.inputProcessor.touchUp(gx, gy, 0, Input.Buttons.LEFT)
                                    assertTrue(session.selectedIds.isEmpty(), "Screen click on fog building ghost must keep selection empty")
                                    captureIfEnabled(
                                        "04_fog_building_ghost_cold_grey.png",
                                        "Cold-grey monochrome fog building ghosts (zero faction tint, zero health/progress bars, zero shadow, unselectable) | $visualIdentitySummary",
                                    )

                                    // Set up simultaneous 3-color engineering FX right next to visible CC using verified passable anchors!
                                    @Suppress("UNCHECKED_CAST")
                                    val anchors = (st["passableLandAnchors"] as? List<Map<String, Double>>).orEmpty()
                                        .map { Position(it.getValue("x"), it.getValue("y")) }
                                    val nearAnchors = anchors
                                        .filter { kotlin.math.hypot(it.x - ccWorld.x, it.y - ccWorld.y) in 80.0..280.0 }
                                    buildSitePos = nearAnchors.getOrElse(1) { Position(ccWorld.x - 110.0, ccWorld.y) }
                                    repairTargetPos = nearAnchors.getOrElse(2) { Position(ccWorld.x, ccWorld.y + 110.0) }
                                    reclaimTargetPos = nearAnchors.getOrElse(0) { Position(ccWorld.x + 110.0, ccWorld.y) }
                                    builderBuildPos = Position(buildSitePos.x, buildSitePos.y + 52.0)
                                    builderRepairPos = Position(repairTargetPos.x, repairTargetPos.y + 52.0)
                                    builderReclaimPos = Position(reclaimTargetPos.x, reclaimTargetPos.y + 52.0)
                                    knownUnitIdsBeforeFx = session.observation.units.map { it.unitId }.toSet()

                                    session.submitSandboxCommand("/spawn builder ${builderBuildPos.x.toInt()} ${builderBuildPos.y.toInt()} p1")
                                    session.submitSandboxCommand("/spawn builder ${builderRepairPos.x.toInt()} ${builderRepairPos.y.toInt()} p1")
                                    session.submitSandboxCommand("/spawn builder ${builderReclaimPos.x.toInt()} ${builderReclaimPos.y.toInt()} p1")
                                    session.submitSandboxCommand("/spawn $factoryTypeId ${repairTargetPos.x.toInt()} ${repairTargetPos.y.toInt()} p1")
                                    session.submitSandboxCommand("/spawn $factoryTypeId ${reclaimTargetPos.x.toInt()} ${reclaimTargetPos.y.toInt()} p1")
                                    val fxMidX = (buildSitePos.x + repairTargetPos.x + reclaimTargetPos.x) / 3.0
                                    val fxMidY = (buildSitePos.y + repairTargetPos.y + reclaimTargetPos.y) / 3.0 + 18.0
                                    bootstrap.setCameraForAutomation(fxMidX, fxMidY, zoom = 1.75)
                                    targetStepIndex = session.observation.stepIndex + 6L
                                    phase = 10
                                    waitFrames = 6
                                }
                                10 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val fresh = session.observation.units.filter { it.alive && it.unitId !in knownUnitIdsBeforeFx }
                                    val repTarget = fresh.firstOrNull { u ->
                                        u.typeId == factoryTypeId &&
                                            kotlin.math.hypot(u.position.x - repairTargetPos.x, u.position.y - repairTargetPos.y) < 64.0
                                    }
                                    val recTarget = fresh.firstOrNull { u ->
                                        u.typeId == factoryTypeId &&
                                            kotlin.math.hypot(u.position.x - reclaimTargetPos.x, u.position.y - reclaimTargetPos.y) < 64.0
                                    }
                                    val freshBuilders = fresh.filter { it.typeId == "builder" }
                                    val bBuild = freshBuilders.minByOrNull { kotlin.math.hypot(it.position.x - builderBuildPos.x, it.position.y - builderBuildPos.y) }
                                    val bRepair = freshBuilders.minByOrNull { kotlin.math.hypot(it.position.x - builderRepairPos.x, it.position.y - builderRepairPos.y) }
                                    val bReclaim = freshBuilders.minByOrNull { kotlin.math.hypot(it.position.x - builderReclaimPos.x, it.position.y - builderReclaimPos.y) }
                                    if (repTarget == null || recTarget == null || bBuild == null || bRepair == null || bReclaim == null) return
                                    repairTargetId = repTarget.unitId
                                    reclaimTargetId = recTarget.unitId
                                    builderBuildId = bBuild.unitId
                                    builderRepairId = bRepair.unitId
                                    builderReclaimId = bReclaim.unitId
                                    // Damage repair target by 80% right before issuing orders so repair beam stays active
                                    val dmg = -((repTarget.maxHealth ?: 1000.0) * 0.80).toInt()
                                    val rDmg = session.submitSandboxCommand("/health ${repTarget.unitId} $dmg")
                                    assertTrue(
                                        rDmg.status != com.rustedwarfare.reforge.core.sim.SandboxCommandStatus.REJECTED,
                                        "Failed to damage repair target: $rDmg",
                                    )
                                    targetStepIndex = session.observation.stepIndex + 2L
                                    phase = 11
                                    waitFrames = 3
                                }
                                11 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val bBuild = session.frame.unitsById[checkNotNull(builderBuildId)]!!
                                    val bRepair = session.frame.unitsById[checkNotNull(builderRepairId)]!!
                                    val bReclaim = session.frame.unitsById[checkNotNull(builderReclaimId)]!!
                                    // 1. BUILD (emerald/cyan-green beam + bottom-up construction scanline)
                                    session.select(bBuild.position, SelectionMode.REPLACE)
                                    session.build(factoryTypeId, buildSitePos, append = false, clearSelectionOnSingle = true)
                                    // 2. REPAIR (sky-blue beam)
                                    session.select(bRepair.position, SelectionMode.REPLACE)
                                    session.repair(checkNotNull(repairTargetId), append = false)
                                    // 3. RECLAIM (forge rust-orange beam)
                                    session.select(bReclaim.position, SelectionMode.REPLACE)
                                    session.reclaim(checkNotNull(reclaimTargetId), append = false)
                                    // Deselect so selection rings don't clutter the beams
                                    session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
                                    // Advance 12 sim ticks so all 3 builders are actively firing composite nano beams + sparks + scanline
                                    targetStepIndex = session.observation.stepIndex + 12L
                                    phase = 12
                                    waitFrames = 8
                                }
                                12 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val byId = session.frame.unitsById
                                    val activeKinds = session.observation.units.mapNotNull { w ->
                                        val task = w.tasks.firstOrNull { it.targetUnitId != null } ?: return@mapNotNull null
                                        val tgt = task.targetUnitId?.let { byId[it] } ?: return@mapNotNull null
                                        when {
                                            task.kind == com.rustedwarfare.reforge.core.sim.UnitTaskKind.RECLAIM -> "RECLAIM"
                                            tgt.constructionProgress < 0.999f -> "BUILD"
                                            else -> "REPAIR"
                                        }
                                    }.toSet()
                                    assertEquals(
                                        setOf("BUILD", "REPAIR", "RECLAIM"),
                                        activeKinds,
                                        "Expected all 3 engineering beam kinds active simultaneously, got $activeKinds",
                                    )
                                    // State 3: Simultaneous 3-color composite engineering beams + weld spots + sparks + construction scanline
                                    captureIfEnabled(
                                        "03_engineering_three_color_beams_sparks.png",
                                        "3-color composite engineering beams: BUILD emerald+scanline, REPAIR sky-blue, RECLAIM rust-orange | $visualIdentitySummary",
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

            failure.get()?.let { throw AssertionError("UI-P008-005 5-state visual gate failed: ${it.message}", it) }
        }
    }
}
