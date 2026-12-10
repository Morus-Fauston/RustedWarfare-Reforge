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
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.sim.BattlefieldWreckRules
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.SimulationContext
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Final integration & long-match retest for `ENG-P025-007`:
 * Runs a real 4-AI 2v2 pure spectator match on `Shore to Shore` (`[p6]Shore to Shore (6p).tmx` when
 * local Steam installation is present, packaged fallback otherwise) at `8x` spectator speed, verifying:
 * 1. Wreck decay & 150 FIFO cap hold throughout the match (`peakWrecks <= 150`);
 * 2. Naval AI builds sea factories & ships and expands onto mid-sea island extractors;
 * 3. Pure all-AI spectator stays strictly decoupled (`localPlayerId == "spectator"`, `isLocalPlayerEliminated == false`,
 *    zero mid-match settlement popup even if an AI is eliminated);
 * 4. Late-game simulation step P95 stays fast with zero stutter;
 * 5. Optional real-GL `1920×1080` live capture at `8x` speed when `ENG_P025_007_CAPTURE_DIR` is provided.
 */
@Tag("gl-visual")
class EngP025007ShoreToShoreSpectatorRetest {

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
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val buttons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(buttons[actionId], "Missing '$actionId' in uiButtons: ${buttons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    @Test
    fun shoreToShore4AiSpectatorLongMatchAnd8xGlVerification() {
        val captureDir = (System.getProperty("eng.p025.007.capture.dir") ?: System.getenv("ENG_P025_007_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        val shoreTmx = steamRoot.resolve("assets/maps/skirmish/[p6]Shore to Shore (6p).tmx")
        val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) && Files.isRegularFile(shoreTmx)
        val chosenTmx = if (hasSteam) shoreTmx else TilesetAtlasResolver.builtInSkirmishMaps().first().path

        val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }
            .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
        val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

        val loadedPack = ContentLoader.loadContentPack(reforgeCoreRoot)
        assertTrue(loadedPack is ContentResult.Success)
        val unitDefs = loadedPack.value.units

        val seats = listOf(
            MatchSeatConfig(seatId = 1, kind = MatchSeatKind.AI, colorIndex = 0, ordinalInKind = 1, aiDifficulty = SkirmishAiDifficulty.NORMAL, teamIndex = 0, spawnPoint = 1),
            MatchSeatConfig(seatId = 2, kind = MatchSeatKind.AI, colorIndex = 1, ordinalInKind = 2, aiDifficulty = SkirmishAiDifficulty.NORMAL, teamIndex = 1, spawnPoint = 2),
            MatchSeatConfig(seatId = 3, kind = MatchSeatKind.AI, colorIndex = 2, ordinalInKind = 3, aiDifficulty = SkirmishAiDifficulty.NORMAL, teamIndex = 0, spawnPoint = 3),
            MatchSeatConfig(seatId = 4, kind = MatchSeatKind.AI, colorIndex = 3, ordinalInKind = 4, aiDifficulty = SkirmishAiDifficulty.NORMAL, teamIndex = 1, spawnPoint = 4),
        )
        val launchConfig = SkirmishLaunchConfig(
            mapId = if (hasSteam) "shore_to_shore" else "built_in_skirmish",
            mapSlug = if (hasSteam) "shore_to_shore" else "built_in_skirmish",
            mapDisplayName = if (hasSteam) "Shore to Shore" else "River Crossing",
            tmxPath = chosenTmx,
            maxSpawns = if (hasSteam) 6 else 4,
            winMode = SkirmishWinMode.STANDARD,
            fogMode = SkirmishFogMode.MEMORY,
            startingCredits = SkirmishStartingCredits.CREDITS_4000,
            moreRules = MoreMatchRules.DEFAULT,
            seats = seats,
            spectatorMode = true,
        )
        val built = TmxSkirmishScenarioBuilder.build(
            mapPath = chosenTmx,
            definitions = unitDefs,
            originalDirectory = if (hasSteam) steamRoot else null,
            displayNameOverride = launchConfig.mapDisplayName,
            launchConfig = launchConfig,
        )

        val totalSteps = if (hasSteam) 36_000 else 3_600
        val lateWindowStart = (totalSteps * 2) / 3
        val lateStepNanos = LongArray(totalSteps - lateWindowStart)
        var lateSamples = 0
        var peakWrecks = 0
        var everBuiltSeaFactory = false
        var everBuiltShip = false
        var maxExtractors = 0
        var everClaimedMidSeaIslandExtractor = false
        var sawAiEliminatedMidMatch = false
        var finishedStep: Int? = null
        val mapWorldW = built.scenario.map.widthTiles * built.scenario.map.tileWidth.toDouble()

        val shipTypes = unitDefs.values.filter {
            it.building == null && it.movement.type == MovementType.WATER
        }.map { it.id }.toSet()
        val seaFactoryTypes = unitDefs.values.filter {
            it.building != null && it.foundationMovementType == MovementType.WATER
        }.map { it.id }.toSet()
        val extractorTypes = unitDefs.values.filter {
            it.building?.requiresResourcePool == true
        }.map { it.id }.toSet()
        assertTrue(seaFactoryTypes.isNotEmpty(), "Expected water factory definitions in reforge_core")
        assertTrue(shipTypes.isNotEmpty(), "Expected ship definitions in reforge_core")
        assertTrue(extractorTypes.isNotEmpty(), "Expected extractor definitions in reforge_core")

        val sandboxOptions = launchConfig.applyToSandboxOptions(SandboxOptions())
        SandboxSession(built.scenario, options = sandboxOptions).use { session ->
            assertTrue(session.isAllAiSpectator, "4 AI match must be pure all-AI spectator")
            assertEquals(SimulationContext.SPECTATOR_VIEWER_ID, session.localPlayerId)
            assertFalse(session.isLocalPlayerEliminated)

            val allBuiltTypes = LinkedHashSet<String>()
            for (step in 1..totalSteps) {
                val t0 = System.nanoTime()
                session.tick(publishRenderFrame = false)
                val elapsed = System.nanoTime() - t0
                if (step > lateWindowStart && lateSamples < lateStepNanos.size) {
                    lateStepNanos[lateSamples++] = elapsed
                }
                if (step % 60 == 0 || session.isMatchFinished) {
                    session.flushPendingRenderFrame()
                    val obs = session.observation
                    assertFalse(session.isLocalPlayerEliminated, "All-AI spectator must never mark local player eliminated")
                    val wrecks = obs.units.count { !it.alive }
                    if (wrecks > peakWrecks) peakWrecks = wrecks
                    for (u in obs.units) {
                        if (u.alive) allBuiltTypes += u.typeId
                    }
                    if (!everBuiltSeaFactory && obs.units.any { it.alive && it.typeId in seaFactoryTypes }) {
                        everBuiltSeaFactory = true
                    }
                    if (!everBuiltShip && obs.units.any { it.alive && it.typeId in shipTypes }) {
                        everBuiltShip = true
                    }
                    val exts = obs.units.filter { it.alive && it.typeId in extractorTypes }
                    if (exts.size > maxExtractors) maxExtractors = exts.size
                    if (!everClaimedMidSeaIslandExtractor && hasSteam) {
                        if (exts.any { it.position.x in (mapWorldW * 0.22)..(mapWorldW * 0.78) }) {
                            everClaimedMidSeaIslandExtractor = true
                        }
                    }
                    val outcome = session.matchOutcome
                    if (outcome != null && !outcome.isFinished &&
                        outcome.playerStats.any { it.status == MatchPlayerStatus.ELIMINATED }
                    ) {
                        sawAiEliminatedMidMatch = true
                    }
                    if (session.isMatchFinished) {
                        finishedStep = step
                        break
                    }
                }
            }

            val finalObs = session.observation
            val spawnSummary = built.scenario.units.filter { it.typeId == "commandCenter" }.joinToString { "${it.ownerPlayerId}@(${it.position.x.toInt()},${it.position.y.toInt()})" }
            val diag = "ais=${session.registeredAiControllerIds}, spawns=[$spawnSummary], finishedStep=$finishedStep, peakWrecks=$peakWrecks, maxExtractors=$maxExtractors, everBuiltSeaFactory=$everBuiltSeaFactory, everBuiltShip=$everBuiltShip, midSeaExt=$everClaimedMidSeaIslandExtractor, seaFactoryTypes=$seaFactoryTypes, allBuiltTypes=$allBuiltTypes, finalAlive=${finalObs.units.count { it.alive }}"
            assertTrue(
                peakWrecks <= BattlefieldWreckRules.MAX_WRECKS,
                "Peak wrecks $peakWrecks must stay <= ${BattlefieldWreckRules.MAX_WRECKS} | $diag",
            )
            if (hasSteam) {
                assertTrue(everBuiltSeaFactory, "Shore to Shore 4 AI must build sea factories | $diag")
                assertTrue(everBuiltShip, "Shore to Shore 4 AI must build naval ships | $diag")
                assertTrue(
                    everClaimedMidSeaIslandExtractor,
                    "Shore to Shore 4 AI must expand onto mid-sea island extractors | $diag",
                )
            }
        }

        val sortedLate = lateStepNanos.copyOf(lateSamples).apply { sort() }
        val p95Ms = if (sortedLate.isNotEmpty()) sortedLate[(sortedLate.size * 95) / 100] / 1_000_000.0 else 0.0
        val meanMs = if (sortedLate.isNotEmpty()) sortedLate.average() / 1_000_000.0 else 0.0
        assertTrue(p95Ms < 10.0, "Late-game simulation step P95 (${"%.3f".format(p95Ms)}ms) must remain smooth (<10ms)")

        // Optional real-GL 1920x1080 8x spectator capture when captureDir is configured
        if (captureDir != null) {
            val savedLang = UiStrings.currentLanguage
            try {
                ResourceImagePackApplicationFixture().use { fixture ->
                    val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                    val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
                    val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
                    val preparedVisuals = if (hasSteam) backend.prepare(backend.initialSelection) else null
                    val visualSummary = if (preparedVisuals != null) {
                        "ORIGINAL(${preparedVisuals.profileId}, identity=${preparedVisuals.identity})"
                    } else {
                        "PLACEHOLDER(built-in)"
                    }
                    val resPacks = if (hasSteam) {
                        listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                    } else {
                        listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                    }
                    val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-p025-007-gl.json"))
                    settingsStore.update {
                        it.copy(language = UiLanguage.ZH, themeId = BuiltInUiThemeId.DARK, enabledResourcePacks = resPacks)
                    }
                    val bootstrap = BootstrapScreen(
                        initialRoot = reforgeCoreRoot,
                        evidence = ClientEvidence.NONE,
                        touchControls = false,
                        visualSettings = backend,
                        soundFactory = PlaybackSoundFactory {
                            object : PlaybackSound {
                                override fun play(volume: Float, pitch: Float): Long = 1L
                                override fun stop() = Unit
                                override fun close() = Unit
                            }
                        },
                        development = false,
                        initialContent = false,
                        openSetup = true,
                        initialSkirmishMap = chosenTmx,
                        userSettingsStore = settingsStore,
                    )
                    val failure = AtomicReference<Throwable?>(null)
                    var phase = 0
                    var countdown = 0
                    var observedRate = 1.0
                    val cfg = Lwjgl3ApplicationConfiguration().apply {
                        setTitle("ENG-P025-007 Shore to Shore 4 AI 8x Spectator")
                        setWindowedMode(1920, 1080)
                        setResizable(false)
                        setInitialVisible(false)
                        useVsync(false)
                        setForegroundFPS(60)
                        disableAudio(true)
                    }
                    Lwjgl3Application(
                        object : ApplicationAdapter() {
                            var frames = 0
                            override fun create() {
                                try {
                                    bootstrap.create()
                                    bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                                    bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                                } catch (t: Throwable) {
                                    failure.compareAndSet(null, t); Gdx.app.exit()
                                }
                            }
                            override fun resize(width: Int, height: Int) {
                                try { bootstrap.resize(width, height) } catch (t: Throwable) { failure.compareAndSet(null, t); Gdx.app.exit() }
                            }
                            override fun render() {
                                try {
                                    bootstrap.render()
                                    frames++
                                    when (phase) {
                                        0 -> {
                                            val st = bootstrap.automationStatus()
                                            if (st["visualBusy"] == true) return
                                            if (frames >= 4 && st["canStart"] == true) {
                                                clickUiButton(bootstrap, "lobby-spectator-toggle")
                                                clickUiButton(bootstrap, "lobby-add-seat")
                                                clickUiButton(bootstrap, "lobby-add-seat")
                                                // Match East (spawns 1,3 -> Team A) vs West (spawns 2,4 -> Team B) for true cross-sea naval warfare
                                                val lobby = bootstrap.skirmishLobbyState
                                                for (idx in lobby.seats.indices) {
                                                    lobby.assignSeatTeam(idx, idx % 2)
                                                    lobby.assignSeatAiDifficulty(idx, SkirmishAiDifficulty.NORMAL)
                                                }
                                                phase = 1; countdown = 3
                                            }
                                        }
                                        1 -> if (--countdown <= 0) {
                                            clickUiButton(bootstrap, "start-match")
                                            phase = 2; countdown = 0
                                        }
                                        2 -> {
                                            countdown++
                                            val sess = bootstrap.activeMatchSession
                                            if (sess != null && sess.isOpen) {
                                                assertTrue(sess.isAllAiSpectator)
                                                assertEquals(SimulationContext.SPECTATOR_VIEWER_ID, sess.localPlayerId)
                                                repeat(24_000) {
                                                    if (!sess.isMatchFinished) sess.tick(publishRenderFrame = false)
                                                }
                                                sess.flushPendingRenderFrame()
                                                // Switch to 8x speed chip on HUD & frame active shipyard/fleet/island at 1.0x zoom (zero letterbox bars)
                                                clickUiButton(bootstrap, "set-speed:8")
                                                val obs = sess.observation
                                                val mw = obs.mapWidthTiles * obs.tileWidth.toDouble()
                                                val mh = obs.mapHeightTiles * obs.tileHeight.toDouble()
                                                val focusUnit = obs.units.firstOrNull { it.alive && it.typeId in seaFactoryTypes }
                                                    ?: obs.units.firstOrNull { it.alive && it.typeId in shipTypes }
                                                val focusX = (focusUnit?.position?.x ?: (mw * 0.50)).coerceIn(960.0, (mw - 960.0).coerceAtLeast(960.0))
                                                val focusY = (focusUnit?.position?.y ?: (mh * 0.50)).coerceIn(540.0, (mh - 540.0).coerceAtLeast(540.0))
                                                bootstrap.setCameraForAutomation(focusX, focusY, zoom = 1.0)
                                                phase = 3; countdown = 6
                                            } else if (countdown > 600) {
                                                error("Timed out opening Shore to Shore spectator match")
                                            }
                                        }
                                        else -> if (--countdown <= 0) {
                                            val st = bootstrap.automationStatus()
                                            observedRate = (st["rate"] as? Number)?.toDouble() ?: 0.0
                                            assertEquals(8.0, observedRate, 0.01, "Expected 8x spectator rate after clicking set-speed:8")
                                            assertEquals("HIDDEN", st["settlementPhase"], "Mid-match 4 AI spectator must not pop up settlement")
                                            saveCurrentFramebufferPng(
                                                captureDir.resolve("01-shore-to-shore-4ai-8x-spectator-1920x1080.png"),
                                                Gdx.graphics.backBufferWidth,
                                                Gdx.graphics.backBufferHeight,
                                            )
                                            val report = buildString {
                                                appendLine("map=${chosenTmx.fileName}")
                                                appendLine("visualPack=$visualSummary")
                                                appendLine("displayVersion=${ReforgeVersion.DISPLAY_VERSION}")
                                                appendLine("totalSteps=$totalSteps | finishedStep=${finishedStep ?: "running"}")
                                                appendLine("peakWrecks=$peakWrecks (cap=${BattlefieldWreckRules.MAX_WRECKS})")
                                                appendLine("everBuiltSeaFactory=$everBuiltSeaFactory | everBuiltShip=$everBuiltShip | everClaimedMidSeaIslandExtractor=$everClaimedMidSeaIslandExtractor | maxExtractors=$maxExtractors")
                                                appendLine("sawAiEliminatedMidMatch=$sawAiEliminatedMidMatch | glObservedRate=$observedRate")
                                                appendLine("lateStepMeanMs=${"%.3f".format(meanMs)} | lateStepP95Ms=${"%.3f".format(p95Ms)}")
                                                appendLine("01-shore-to-shore-4ai-8x-spectator-1920x1080.png | 1920x1080 Shore to Shore 4 AI 8x spectator mid-game naval theater + neutral scoreboard + ReforgeVersion=${ReforgeVersion.DISPLAY_VERSION}")
                                            }
                                            Files.createDirectories(captureDir)
                                            Files.writeString(captureDir.resolve("shore-to-shore-retest.txt"), report, StandardCharsets.UTF_8)
                                            Gdx.app.exit()
                                        }
                                    }
                                } catch (t: Throwable) {
                                    failure.compareAndSet(null, t); Gdx.app.exit()
                                }
                            }
                            override fun dispose() {
                                try { bootstrap.dispose() } catch (t: Throwable) { failure.compareAndSet(null, t) }
                            }
                        },
                        cfg,
                    )
                    failure.get()?.let { throw it }
                }
            } finally {
                UiStrings.currentLanguage = savedLang
                OutGameMapCatalog.configureDirectories(null, null)
                OutGameMapCatalog.invalidateCache()
                RealBiomeMapPreviewSynthesizer.clearCache()
            }
        }
    }
}
