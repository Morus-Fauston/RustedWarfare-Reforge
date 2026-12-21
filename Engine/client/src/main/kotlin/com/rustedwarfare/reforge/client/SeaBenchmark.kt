package com.rustedwarfare.reforge.client
import com.rustedwarfare.reforge.client.UserSettings.FrameRateLimit

import com.badlogic.gdx.Gdx
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.replay.ReplayArchive
import com.rustedwarfare.reforge.client.session.OfflineRate
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

internal class SeaBenchmark(
    val original: Boolean = false, val seed: Long = if (original) 73 else 12345, val target: Int = 6000,
    val fps: FrameRateLimit = FrameRateLimit.FPS_60, val receipt: ((Path?) -> Unit)? = null,
) {
    init { require(target in 1200..60000 && seed in 0..2147483647L) }

    private var startStep = -1L
    private var started = 0L
    private var elapsedNs = 0L
    var rate = 0.0
        private set

    fun config(directory: Path?): SkirmishLaunchConfig {
        val id = if (original) "shore" else "cross-sea-3v3"
        val map = if (original) {
            requireNotNull(directory).resolve("assets/maps/skirmish/[p6]Shore to Shore (6p).tmx").also {
                require(Files.isRegularFile(it))
            }
        } else null
        return SkirmishLaunchConfig(
            mapId = id, mapSlug = id, mapDisplayName = if (original) "Shore to Shore" else id,
            tmxPath = map, catalogSceneId = id.takeUnless { original }, maxSpawns = 6,
            winMode = SkirmishWinMode.STANDARD, fogMode = SkirmishFogMode.MEMORY,
            startingCredits = SkirmishStartingCredits.CREDITS_4000, moreRules = MoreMatchRules.DEFAULT,
            seats = (1..6).map { MatchSeatConfig(it, MatchSeatKind.AI, it - 1, it, teamIndex = (it - 1) % 2, spawnPoint = it) },
            spectatorMode = true, randomSeed = seed,
        )
    }

    // Sample at the first complete frame on either side. Never interrupt an authoritative step.
    fun observe(step: Long, now: Long): Boolean {
        if (startStep < 0 && step >= 600) {
            startStep = step
            started = now
        }
        if (step < target) return false
        check(now > started && step < target + 12)
        elapsedNs = now - started
        rate = (step - startStep) * 1e9 / (60.0 * elapsedNs)
        return true
    }

    fun environment(thermal: Int?): String {
        val scene = if (original) "shore" else "public"
        val version = ReforgeVersion.DISPLAY_VERSION.removePrefix("v")
        return ""","scene":"$scene","version":"$version","seed":$seed,"target":$target,"fps":${fps.fps},
            "thermalStatus":$thermal,"startStep":$startStep,"elapsedNs":$elapsedNs,"steadyRate":$rate"""
    }
}

internal class BenchmarkController(private val screen: BootstrapScreen) {
    private val launch get() = screen.launchCoordinator
    private val game get() = screen.inGameScreen
    val overlay = BenchmarkOverlay(screen)
    private var pending: SeaBenchmark? = null
    var active: SeaBenchmark? = null
        private set
    private var settings: UserSettings? = null
    private var entered = false

    fun request(run: SeaBenchmark) {
        if (active != null || pending != null || game.hasSession || launch.loading || screen.saveControls.open) {
            run.receipt?.invoke(null)
            return
        }
        overlay.close()
        pending = run
    }

    fun beginIfReady() {
        val run = pending ?: return
        if (screen.packState.busy || screen.visualState?.busy == true) return
        pending = null
        try {
            check(!game.hasSession && !launch.loading && screen.diagnosticsDirectory != null)
            val config = run.config(if (run.original) screen.packSettings.currentOriginalDirectory() else null)
            settings = screen.effectiveSettingsStore.effective.copy(frameRateLimit = run.fps)
            active = run
            launch.startBenchmark(config)
        } catch (failure: Exception) {
            fail(run, failure)
        }
    }

    fun userSettings(): UserSettings = settings ?: screen.effectiveSettingsStore.effective

    fun beforeFrame() {
        val run = active ?: return
        if (launch.loading) return
        val session = game.session
        if (session == null || !session.isAllAiSpectator || session.registeredAiControllerIds.size != 6) {
            fail(run, IllegalStateException("Benchmark requires six active seats"))
        } else if (session.scenario.combatContract?.worldSeed?.toLong() != run.seed) {
            fail(run, IllegalStateException("Unexpected benchmark seed"))
        } else if (!entered) {
            game.selectRate(OfflineRate.OCTUPLE, launch.generation)
            entered = true
        }
    }

    fun afterFrame() {
        val run = active ?: return
        if (!entered || screen.paused) return
        try {
            val session = requireNotNull(game.session)
            val step = session.observation.stepIndex
            if (!run.observe(step, System.nanoTime())) {
                check(!session.isMatchFinished)
                return
            }
            val archive = ReplayArchive(requireNotNull(screen.diagnosticsDirectory))
            val tape = requireNotNull(session.recorder).snapshot()
            check(tape.lastStep.toLong() == step)
            val profiler = screen.hotspotProfiler
            val file = requireNotNull(archive.store(profiler, tape))
            val zip = archive.export(file, run, screen.thermalStatus)
            val result = profiler.buildSummary()
            val calls = profiler.medianDrawCalls()
            val frame = result.frameWorkMs
            val rows = listOf(
                UiStrings.get("bench.speed") to String.format(Locale.ROOT, "%.2f×", run.rate),
                "P50 / P95 / P99 (ms)" to String.format(Locale.ROOT, "%.2f / %.2f / %.2f", frame.p50, frame.p95, frame.p99),
                "renderCalls (P50)" to calls.toString(),
                UiStrings.get("bench.gc") to (result.memory.gcCountDelta?.toString() ?: "N/A"),
            )
            finish()
            overlay.show(rows, zip)
            run.receipt?.invoke(zip)
        } catch (failure: Exception) {
            fail(run, failure)
        }
    }

    fun cancel() {
        pending?.let {
            pending = null
            it.receipt?.invoke(null)
        }
        val run = active ?: return
        finish()
        run.receipt?.invoke(null)
    }

    private fun fail(run: SeaBenchmark, failure: Exception) {
        Gdx.app.error("benchmark", "Benchmark unavailable", failure)
        finish()
        overlay.show(emptyList(), null)
        run.receipt?.invoke(null)
    }

    private fun finish() {
        entered = false
        settings = null
        if (active != null) launch.endBenchmark()
        active = null
    }
}


internal fun BootstrapScreen.replayAction(export: Boolean, path: Path? = null) {
        exportNotice = null
        launchCoordinator.loadError = null
        try {
            val archive = diagnosticsDirectory?.let { com.rustedwarfare.reforge.client.replay.ReplayArchive(it) }
            if (export) {
                val files = requireNotNull(archive)
                val active = inGameScreen.session
                val target = if (active == null) files.exportLatest() else {
                    val tape = requireNotNull(active.recorder).snapshot()
                    files.export(requireNotNull(files.store(hotspotProfiler, tape)))
                }
                hostPort.shareDiagnostics(target)
                exportNotice = UiStrings.get(if (isAndroidPlatform) "replay.exported" else "replay.copied")
            } else launchCoordinator.replay(path ?: requireNotNull(archive).latestPlayable())
        } catch (failure: Exception) {
            launchCoordinator.loadError = UiStrings.get("replay.unavailable")
            Gdx.app?.error("replay", "Replay operation failed", failure)
        }
        outGameShell.invalidate()
    }
