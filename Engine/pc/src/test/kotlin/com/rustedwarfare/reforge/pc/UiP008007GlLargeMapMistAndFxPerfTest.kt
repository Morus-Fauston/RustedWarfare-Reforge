package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitObservation
import org.junit.jupiter.api.Tag
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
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
 * True-OpenGL large-map frame-time & FPS performance verification (`UI-P008-007` / `D-127 §4`):
 * Measures real render-loop frame duration (`System.nanoTime()` around `BootstrapScreen.render()`) on a large map
 * with classic fog (`MEMORY`) and 9 concurrent builders firing BUILD/REPAIR/RECLAIM composite beams + sparks:
 * - `DYNAMIC_MIST` at `1x` speed (must sustain 60 FPS budget: avg frame time < 16.67 ms);
 * - `DYNAMIC_MIST` at `4x` speed (no material regression: avg frame time < 25.0 ms);
 * - `SMOOTH` fallback at `1x` speed (same camera & scene baseline for direct delta comparison).
 */
@Tag("gl-visual")
class UiP008007GlLargeMapMistAndFxPerfTest {

    private data class FrameStats(
        val label: String,
        val samples: Int,
        val avgMs: Double,
        val p95Ms: Double,
        val maxMs: Double,
        val effectiveFps: Double,
    )

    private fun summarize(label: String, nanos: List<Long>): FrameStats {
        val ms = nanos.map { it / 1_000_000.0 }.sorted()
        val avg = ms.average()
        val p95 = ms[((ms.size - 1) * 0.95).toInt().coerceIn(0, ms.lastIndex)]
        val max = ms.last()
        val fps = if (avg > 0.0) 1000.0 / avg else 9999.0
        return FrameStats(label, ms.size, avg, p95, max, fps)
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
    fun largeMapDynamicMistAndMultiBuilderFxSustains60FpsAt1xAndStaysHealthyAt4x() {
        assertEquals("v0.9.24", ReforgeVersion.DISPLAY_VERSION)
        val perfDir = (System.getProperty("ui.p008.007.perf.dir") ?: System.getenv("UI_P008_007_PERF_DIR"))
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
            val statsRef = AtomicReference<List<FrameStats>>(emptyList())
            val mapLabelRef = AtomicReference(chosenTmx.fileName.toString())
            val savedLang = UiStrings.currentLanguage

            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("UI-P008-007 Large-Map Dynamic Mist & Engineering FX Perf")
                setWindowedMode(winW, winH)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
                setForegroundFPS(0)
            }

            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private var phase = 0
                    private var waitFrames = 0
                    private var phaseStartNanos = System.nanoTime()
                    private var targetStepIndex = -1L
                    private var factoryTypeId = "landFactory"
                    private var buildSites = listOf<Position>()
                    private var repairSites = listOf<Position>()
                    private var reclaimSites = listOf<Position>()
                    private var knownIds = emptySet<String>()
                    private val mist1xNanos = ArrayList<Long>(64)
                    private val mist4xNanos = ArrayList<Long>(64)
                    private val smooth1xNanos = ArrayList<Long>(64)
                    private val measureCount = 60

                    override fun create() {
                        bootstrap.create()
                        bootstrap.resize(winW, winH)
                        phaseStartNanos = System.nanoTime()
                    }

                    override fun resize(width: Int, height: Int) {
                        bootstrap.resize(width, height)
                    }

                    override fun render() {
                        val t0 = System.nanoTime()
                        try {
                            bootstrap.render()
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                            Gdx.app.exit()
                            return
                        }
                        val elapsedRenderNanos = System.nanoTime() - t0
                        try {
                            val wallElapsedSec = (System.nanoTime() - phaseStartNanos) / 1_000_000_000.0
                            if (wallElapsedSec > 60.0) {
                                error("Perf gate timed out in phase $phase (${String.format(Locale.US, "%.1f", wallElapsedSec)}s)")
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
                            val status = bootstrap.automationStatus()
                            when (phase) {
                                0 -> {
                                    if (status["visualBusy"] == true) return
                                    @Suppress("UNCHECKED_CAST")
                                    val buttons = status["uiButtons"] as Map<String, Any?>
                                    if ("skirmish-setup" in buttons) {
                                        clickUiButton(bootstrap, "skirmish-setup")
                                        waitFrames = 5
                                        phase = 1
                                        phaseStartNanos = System.nanoTime()
                                    } else if ("start-match" in buttons && status["canStart"] == true) {
                                        phase = 1
                                        phaseStartNanos = System.nanoTime()
                                    }
                                }
                                1 -> {
                                    if (status["visualBusy"] == true || status["canStart"] != true) return
                                    clickUiButton(bootstrap, "start-match")
                                    waitFrames = 10
                                    phase = 2
                                    phaseStartNanos = System.nanoTime()
                                }
                                2 -> {
                                    if (status["hasSession"] != true) return
                                    val session = bootstrap.activeMatchSession ?: return
                                    val buildCatalog = session.globalConstructionActions.map { it.typeId }
                                    factoryTypeId = buildCatalog.firstOrNull { it.contains("factory", ignoreCase = true) || it.contains("land", ignoreCase = true) }
                                        ?: buildCatalog.firstOrNull { it == "c_turret_t1" }
                                        ?: buildCatalog.first()
                                    @Suppress("UNCHECKED_CAST")
                                    val anchors = status["passableLandAnchors"] as? List<Map<String, Any?>> ?: emptyList()
                                    val p1Anchor = session.observation.units.firstOrNull { it.alive && it.ownerPlayerId == session.localPlayerId }?.position
                                        ?: Position(400.0, 400.0)
                                    val base = anchors.mapNotNull { m ->
                                        val x = (m["x"] as? Number)?.toDouble() ?: return@mapNotNull null
                                        val y = (m["y"] as? Number)?.toDouble() ?: return@mapNotNull null
                                        Position(x, y)
                                    }.firstOrNull { hypot(it.x - p1Anchor.x, it.y - p1Anchor.y) in 140.0..420.0 } ?: p1Anchor

                                    session.submitSandboxCommand("/credits p1 +50000")
                                    knownIds = session.observation.units.map { it.unitId }.toSet()

                                    // Pick 6 distinct guaranteed passable land anchors near p1 base so every spawn succeeds
                                    val candidateAnchors = anchors.mapNotNull { m ->
                                        val x = (m["x"] as? Number)?.toDouble() ?: return@mapNotNull null
                                        val y = (m["y"] as? Number)?.toDouble() ?: return@mapNotNull null
                                        Position(x, y)
                                    }.sortedBy { hypot(it.x - p1Anchor.x, it.y - p1Anchor.y) }
                                    val chosenSites = mutableListOf<Position>()
                                    for (pt in candidateAnchors) {
                                        if (hypot(pt.x - p1Anchor.x, pt.y - p1Anchor.y) < 90.0) continue
                                        if (chosenSites.all { hypot(pt.x - it.x, pt.y - it.y) >= 85.0 }) {
                                            chosenSites += pt
                                            if (chosenSites.size >= 6) break
                                        }
                                    }
                                    while (chosenSites.size < 6) {
                                        val idx = chosenSites.size
                                        chosenSites += Position(base.x - 100.0 + (idx % 3) * 90.0, base.y - 40.0 + (idx / 3) * 90.0)
                                    }

                                    buildSites = chosenSites.subList(0, 2)
                                    repairSites = chosenSites.subList(2, 4)
                                    reclaimSites = chosenSites.subList(4, 6)

                                    for (p in buildSites) {
                                        session.submitSandboxCommand("/spawn builder ${p.x.toInt()} ${(p.y + 36.0).toInt()} p1")
                                    }
                                    for (p in repairSites) {
                                        session.submitSandboxCommand("/spawn $factoryTypeId ${p.x.toInt()} ${p.y.toInt()} p1")
                                        session.submitSandboxCommand("/spawn builder ${p.x.toInt()} ${(p.y + 36.0).toInt()} p1")
                                    }
                                    for (p in reclaimSites) {
                                        session.submitSandboxCommand("/spawn $factoryTypeId ${p.x.toInt()} ${p.y.toInt()} p1")
                                        session.submitSandboxCommand("/spawn builder ${p.x.toInt()} ${(p.y + 36.0).toInt()} p1")
                                    }

                                    val camX = chosenSites.map { it.x }.average()
                                    val camY = chosenSites.map { it.y }.average()
                                    bootstrap.setCameraForAutomation(camX, camY, zoom = 0.80)
                                    targetStepIndex = session.observation.stepIndex + 6L
                                    phase = 3
                                    waitFrames = 5
                                    phaseStartNanos = System.nanoTime()
                                }
                                3 -> {
                                    val session = checkNotNull(bootstrap.activeMatchSession)
                                    val fresh = session.observation.units.filter { it.alive && it.unitId !in knownIds }
                                    val freshBuilders = fresh.filter { it.typeId == "builder" }.toMutableList()
                                    val freshFactories = fresh.filter { it.typeId == factoryTypeId }.toMutableList()
                                    assertTrue(
                                        freshBuilders.size >= 3 && freshFactories.size >= 2,
                                        "Insufficient spawned FX actors: builders=${freshBuilders.size}, factories=${freshFactories.size}",
                                    )

                                    fun takeNearest(pool: MutableList<UnitObservation>, pt: Position): UnitObservation =
                                        pool.minBy { hypot(it.position.x - pt.x, it.position.y - pt.y) }.also { pool.remove(it) }

                                    val buildCount = minOf(buildSites.size, (freshBuilders.size - 2).coerceAtLeast(1))
                                    val buildBuilders = buildSites.take(buildCount).map { takeNearest(freshBuilders, Position(it.x, it.y + 36.0)) }
                                    val repCount = minOf(repairSites.size, freshFactories.size / 2, freshBuilders.size / 2).coerceAtLeast(1)
                                    val repTargets = repairSites.take(repCount).map { takeNearest(freshFactories, it) }
                                    val repBuilders = repairSites.take(repCount).map { takeNearest(freshBuilders, Position(it.x, it.y + 36.0)) }
                                    val recCount = minOf(reclaimSites.size, freshFactories.size, freshBuilders.size)
                                    val recTargets = reclaimSites.take(recCount).map { takeNearest(freshFactories, it) }
                                    val recBuilders = reclaimSites.take(recCount).map { takeNearest(freshBuilders, Position(it.x, it.y + 36.0)) }

                                    for (t in repTargets) {
                                        val dmg = -((t.maxHealth ?: 1000.0) * 0.85).toInt()
                                        session.submitSandboxCommand("/health ${t.unitId} $dmg")
                                    }
                                    for ((b, site) in buildBuilders.zip(buildSites)) {
                                        session.select(b.position, SelectionMode.REPLACE)
                                        session.build(factoryTypeId, site, append = false, clearSelectionOnSingle = true)
                                    }
                                    for ((b, t) in repBuilders.zip(repTargets)) {
                                        session.select(b.position, SelectionMode.REPLACE)
                                        session.repair(t.unitId, append = false)
                                    }
                                    for ((b, t) in recBuilders.zip(recTargets)) {
                                        session.select(b.position, SelectionMode.REPLACE)
                                        session.reclaim(t.unitId, append = false)
                                    }
                                    session.select(Position(-9999.0, -9999.0), SelectionMode.REPLACE)
                                    waitFrames = 15
                                    phase = 4
                                    phaseStartNanos = System.nanoTime()
                                }
                                4 -> {
                                    mist1xNanos += elapsedRenderNanos
                                    if (mist1xNanos.size >= measureCount) {
                                        clickUiButton(bootstrap, "set-speed:4")
                                        waitFrames = 15
                                        phase = 5
                                        phaseStartNanos = System.nanoTime()
                                    }
                                }
                                5 -> {
                                    mist4xNanos += elapsedRenderNanos
                                    if (mist4xNanos.size >= measureCount) {
                                        clickUiButton(bootstrap, "set-speed:1")
                                        settingsStore.update { it.copy(fogEffectMode = FogEffectMode.SMOOTH) }
                                        waitFrames = 15
                                        phase = 6
                                        phaseStartNanos = System.nanoTime()
                                    }
                                }
                                6 -> {
                                    smooth1xNanos += elapsedRenderNanos
                                    if (smooth1xNanos.size >= measureCount) {
                                        val s1xMist = summarize("DYNAMIC_MIST_1x", mist1xNanos)
                                        val s4xMist = summarize("DYNAMIC_MIST_4x", mist4xNanos)
                                        val s1xSmooth = summarize("SMOOTH_1x", smooth1xNanos)
                                        statsRef.set(listOf(s1xMist, s4xMist, s1xSmooth))

                                        val lines = buildList {
                                            add("version=${ReforgeVersion.DISPLAY_VERSION}")
                                            add("map=${mapLabelRef.get()}")
                                            add("visualIdentity=$visualIdentitySummary")
                                            add("resolution=${winW}x${winH}")
                                            for (s in listOf(s1xMist, s4xMist, s1xSmooth)) {
                                                add(
                                                    String.format(
                                                        Locale.US,
                                                        "%s: samples=%d avg=%.2fms p95=%.2fms max=%.2fms effectiveFps=%.1f",
                                                        s.label, s.samples, s.avgMs, s.p95Ms, s.maxMs, s.effectiveFps,
                                                    ),
                                                )
                                            }
                                            val deltaMs = s1xMist.avgMs - s1xSmooth.avgMs
                                            add(String.format(Locale.US, "mist_vs_smooth_1x_delta=%.2fms", deltaMs))
                                        }
                                        val summaryText = lines.joinToString("\n")
                                        println(summaryText)
                                        if (perfDir != null) {
                                            Files.createDirectories(perfDir)
                                            Files.writeString(perfDir.resolve("perf_summary.txt"), "$summaryText\n", StandardCharsets.UTF_8)
                                        }
                                        assertTrue(
                                            s1xMist.avgMs < 16.67,
                                            "1x DYNAMIC_MIST avg frame time exceeded 60 FPS budget (16.67ms): ${s1xMist.avgMs}ms",
                                        )
                                        assertTrue(
                                            s4xMist.avgMs < 25.0,
                                            "4x DYNAMIC_MIST avg frame time regressed above 25.0ms: ${s4xMist.avgMs}ms",
                                        )
                                        Gdx.app.exit()
                                    }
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

            failure.get()?.let { throw AssertionError("UI-P008-007 perf verification failed: ${it.message}", it) }
            assertEquals(3, statsRef.get().size, "Expected all 3 perf measurement phases to complete")
        }
    }
}
