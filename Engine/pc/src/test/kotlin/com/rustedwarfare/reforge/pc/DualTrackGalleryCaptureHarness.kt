package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.rustedwarfare.reforge.client.assets.PreparedVisualAssets
import com.rustedwarfare.reforge.client.session.SandboxFrame
import com.rustedwarfare.reforge.client.render.SandboxGraphics
import com.rustedwarfare.reforge.client.session.SandboxMode
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.render.SandboxRenderResources
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.benchmarks.UnitExhibitionGallery
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import kotlin.math.ceil

internal data class GalleryFrameSnapshot(
    val phaseTag: String,
    val frame: SandboxFrame,
)

internal data class GalleryTrackVisuals(
    val trackName: String,
    val visuals: PreparedVisualAssets,
)

internal object DualTrackGalleryCaptureHarness {
    /**
     * Runs a single headless simulation pass and captures immutable [SandboxFrame] snapshots at the
     * requested 1-based tick counts (sorted ascending), skipping frame projection on uncaptured steps.
     */
    fun captureHeadlessFrames(
        scenario: Scenario,
        captureTicks: List<Pair<String, Int>>,
    ): List<GalleryFrameSnapshot> {
        require(captureTicks.isNotEmpty()) { "At least one capture tick is required" }
        val ordered = captureTicks.sortedBy { it.second }
        require(ordered.first().second >= 1) { "Capture tick must be >= 1" }
        val snapshots = ArrayList<GalleryFrameSnapshot>(ordered.size)
        SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG)).use { session ->
            var currentTick = 0
            for ((phaseTag, targetTick) in ordered) {
                require(targetTick >= currentTick) { "Capture ticks must be non-decreasing" }
                while (currentTick < targetTick) {
                    currentTick++
                    session.tick(publishRenderFrame = (currentTick == targetTick))
                }
                snapshots += GalleryFrameSnapshot(phaseTag = phaseTag, frame = session.frame)
            }
        }
        return snapshots
    }

    /**
     * Renders all [tracks] and [snapshots] inside a single hidden LWJGL3 OpenGL context,
     * offloading PNG encoding to a bounded worker pool using [Deflater.BEST_SPEED].
     */
    fun renderTracksSingleWindow(
        gallery: UnitExhibitionGallery.BuiltGallery,
        snapshots: List<GalleryFrameSnapshot>,
        tracks: List<GalleryTrackVisuals>,
        outDir: Path,
        windowTitle: String,
        fileNameFor: (trackName: String, phaseTag: String, zone: UnitExhibitionGallery.ZoneSummary, partIndex: Int, partCount: Int) -> String,
    ) {
        if (tracks.isEmpty() || snapshots.isEmpty()) return
        Files.createDirectories(outDir)
        val baseResources = SandboxRenderResources.from(gallery.scenario)
        val tempMapDir = Files.createTempDirectory("p021-gallery-mapdir-")
        val encoderThreads = (Runtime.getRuntime().availableProcessors() / 4).coerceIn(2, 4)
        val encoders = CopyOnWriteArrayList<PixmapIO.PNG>()
        val threadLocalPng = ThreadLocal.withInitial {
            PixmapIO.PNG(1440 * 960 * 4 / 2).apply {
                setFlipY(true)
                setCompression(Deflater.BEST_SPEED)
                encoders.add(this)
            }
        }
        val pool = Executors.newFixedThreadPool(encoderThreads) { runnable ->
            Thread(runnable, "gallery-png-encoder").apply { isDaemon = true }
        }
        val permits = Semaphore(encoderThreads * 2)
        val livePixmaps = ConcurrentHashMap.newKeySet<Pixmap>()
        val pendingWrites = ArrayList<Future<*>>(tracks.size * snapshots.size * 24)
        var capturedError: Throwable? = null
        val config = Lwjgl3ApplicationConfiguration().apply {
            setInitialVisible(false)
            setWindowedMode(1440, 960)
            disableAudio(true)
            setTitle(windowTitle)
        }
        try {
            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private var rendered = false
                    private var batch: SpriteBatch? = null

                    override fun create() {
                        try {
                            batch = SpriteBatch()
                        } catch (t: Throwable) {
                            capturedError = t
                            Gdx.app.exit()
                        }
                    }

                    override fun render() {
                        if (rendered || capturedError != null) {
                            Gdx.app.exit()
                            return
                        }
                        rendered = true
                        try {
                            val b = checkNotNull(batch)
                            val cam = OrthographicCamera().apply {
                                setToOrtho(false, 960f, 640f)
                                update()
                            }
                            val fbW = Gdx.graphics.backBufferWidth
                            val fbH = Gdx.graphics.backBufferHeight

                            for (track in tracks) {
                                val trackResources = baseResources.withVisuals(track.visuals)
                                SandboxGraphics.load(trackResources, tempMapDir, fullBattlefield = true).use { g ->
                                    g.projection.zoomAt(480.0, 320.0, scroll = -3.2, keepCenter = true)
                                    val visH = g.projection.mapArea.height / g.projection.scale
                                    for (snapshot in snapshots) {
                                        val shots = computeZoneShots(gallery, visH, track.trackName, snapshot.phaseTag, fileNameFor)
                                        for ((fileName, center) in shots) {
                                            g.projection.centerOn(center)
                                            Gdx.gl.glClearColor(0.05f, 0.08f, 0.07f, 1f)
                                            Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                                            b.projectionMatrix = cam.combined
                                            b.begin()
                                            g.drawTerrain(b, snapshot.frame)
                                            g.drawEntities(b, snapshot.frame, null, emptySet())
                                            b.end()

                                            val outFile = outDir.resolve(fileName)
                                            permits.acquire()
                                            var pixmap: Pixmap? = null
                                            var submitted = false
                                            try {
                                                val captured = Pixmap.createFromFrameBuffer(0, 0, fbW, fbH)
                                                pixmap = captured
                                                livePixmaps.add(captured)
                                                pendingWrites += pool.submit {
                                                    try {
                                                        val png = threadLocalPng.get()
                                                        png.write(FileHandle(outFile.toFile()), captured)
                                                    } finally {
                                                        if (livePixmaps.remove(captured)) {
                                                            captured.dispose()
                                                        }
                                                        permits.release()
                                                    }
                                                }
                                                submitted = true
                                            } finally {
                                                if (!submitted) {
                                                    if (pixmap != null && livePixmaps.remove(pixmap)) {
                                                        pixmap.dispose()
                                                    }
                                                    permits.release()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            var firstWriteError: Throwable? = null
                            for (future in pendingWrites) {
                                try {
                                    future.get()
                                } catch (t: Throwable) {
                                    if (firstWriteError == null) firstWriteError = t
                                }
                            }
                            if (firstWriteError != null) throw firstWriteError
                        } catch (t: Throwable) {
                            capturedError = t
                        } finally {
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        batch?.dispose()
                    }
                },
                config,
            )
            capturedError?.let { throw AssertionError("GL gallery render failed ($windowTitle)", it) }
        } finally {
            pool.shutdown()
            val drained = try {
                pool.awaitTermination(30, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!drained) {
                pool.shutdownNow()
                try {
                    pool.awaitTermination(10, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            for (remaining in livePixmaps.toList()) {
                if (livePixmaps.remove(remaining)) {
                    try {
                        remaining.dispose()
                    } catch (_: Throwable) {
                    }
                }
            }
            if (pool.isTerminated) {
                for (png in encoders) {
                    try {
                        png.dispose()
                    } catch (_: Throwable) {
                    }
                }
            }
            tempMapDir.toFile().deleteRecursively()
        }
    }

    private fun computeZoneShots(
        gallery: UnitExhibitionGallery.BuiltGallery,
        visH: Double,
        trackName: String,
        phaseTag: String,
        fileNameFor: (trackName: String, phaseTag: String, zone: UnitExhibitionGallery.ZoneSummary, partIndex: Int, partCount: Int) -> String,
    ): List<Pair<String, Position>> {
        val shots = ArrayList<Pair<String, Position>>(gallery.zones.size * 2)
        for (z in gallery.zones) {
            val h = z.maxY - z.minY
            val step = (visH * 0.72).coerceAtLeast(220.0)
            val count = ceil((h + 80.0) / step).toInt().coerceAtLeast(1)
            if (count <= 1) {
                shots += fileNameFor(trackName, phaseTag, z, 0, 1) to Position(z.centerX, z.centerY)
            } else {
                for (i in 0 until count) {
                    val frac = (i + 0.5) / count
                    shots += fileNameFor(trackName, phaseTag, z, i, count) to Position(z.centerX, z.minY + h * frac)
                }
            }
        }
        return shots
    }
}
