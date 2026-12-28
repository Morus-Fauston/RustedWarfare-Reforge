package com.rustedwarfare.reforge.client
import com.rustedwarfare.reforge.client.BootstrapScreen.ExternalDocument

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.utils.Align
import com.rustedwarfare.reforge.client.assets.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class BootstrapImports(
    private val screen: BootstrapScreen,
    private val visuals: VisualAssetSettings?,
) : AutoCloseable {
    val modal = com.rustedwarfare.reforge.client.outgame.MapHazardConfirmModal(screen)
    private val requests = ConcurrentLinkedQueue<() -> ExternalDocument>()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "file-import").apply { isDaemon = true } }
    private var pending: Future<Result<ManagedFile>>? = null
    private var notice = ""
    private var remaining = 0f
    internal val status get() = notice.takeIf { pending != null || remaining > 0f }

    fun enqueue(open: () -> ExternalDocument) {
        if (!worker.isShutdown) requests.offer(open)
    }

    fun poll() {
        modal.poll()
        val job = pending
        if (job == null && requests.isEmpty()) return
        if (screen.visualState?.busy == true || screen.packState.busy || !screen.outGameShell.screensInitialized) return
        val store = screen.effectiveSettingsStore
        if (job == null) {
            val open = requests.poll() ?: return
            val importer = ManagedFileImport(
                store.file.toAbsolutePath().parent, screen.packSettings.currentOriginalDirectory(),
                { requireNotNull(visuals).checkImagePack(it) },
                store.effective.knownContentPackPaths.keys + screen.packState.packages.map { it.id },
                screen.visualState?.selection?.packs?.catalog.orEmpty().map { it.id }.toSet(),
                inspectResource = { requireNotNull(visuals).inspectSavedImagePack(it) },
                confirmHazards = modal::awaitImport,
                mapIds = screen.mapPickerScreen.knownManagedMapPackageIds(),
            )
            pending = worker.submit<Result<ManagedFile>> { runCatching { importer.receive(open()) } }
            notice = "wait"
            return
        }
        if (!job.isDone) return
        pending = null
        notice = try {
            val result = job.get().getOrThrow()
            when (result.kind) {
                ManagedKind.CONTENT -> store.update {
                    val entry = requireNotNull(result.id) to result.file.parent.toString()
                    it.copy(knownContentPackPaths = it.knownContentPackPaths + entry)
                }
                ManagedKind.RESOURCE -> {
                    requireNotNull(screen.visualState).acceptManaged(requireNotNull(result.resource))
                    screen.refreshBgmCatalog(force = true)
                }
                ManagedKind.MAP -> screen.mapPickerScreen.refreshManaged()
                ManagedKind.REPLAY -> screen.replayControls.refreshIfOpen()
            }
            screen.settingsScreen.refreshPackLists()
            screen.outGameShell.invalidate()
            result.kind.name
        } catch (_: ImportCancelled) {
            "cancelled"
        } catch (_: DuplicatePack) {
            "duplicate"
        } catch (_: java.util.zip.ZipException) {
            "failed"
        } catch (_: java.io.IOException) {
            "storage"
        } catch (_: SecurityException) {
            "storage"
        } catch (_: Exception) {
            "failed"
        } catch (_: StackOverflowError) {
            "failed"
        }
        remaining = 4f
    }

    fun draw() {
        if (modal.draw()) return
        if (pending == null && remaining <= 0f) return
        remaining -= Gdx.graphics.deltaTime
        if (pending == null && remaining <= 0f) return
        val text = UiStrings.get("import.$notice")
        val font = screen.themeController.fontSet?.body ?: screen.hostPort.fallbackFont()
        val width = screen.viewport.worldWidth
        val w = minOf(width * .9f, GlyphLayout(font, text).width + 48f)
        val layout = GlyphLayout(font, text, Color.WHITE, w - 32f, Align.center, true)
        val footer = screen.mapPickerScreen.takeIf { it.isVisible }?.noticeY(w)
        val h = layout.height + if (footer == null) 32f else 12f
        val x = (width - w) / 2f
        val y = ((footer ?: (screen.viewport.worldHeight / 2f)) - h / 2f)
        screen.viewport.apply()
        screen.shapes.apply {
            projectionMatrix = screen.viewport.camera.combined
            begin(ShapeRenderer.ShapeType.Filled)
            setColor(.08f, .13f, .15f, 1f)
            rect(x, y, w, h)
            if (notice in listOf("failed", "duplicate", "storage")) setColor(1f, .43f, .22f, 1f)
            else setColor(.32f, .85f, .65f, 1f)
            rect(x, y, 4f, h)
            end()
        }
        screen.batch.apply {
            projectionMatrix = screen.viewport.camera.combined
            begin()
            font.draw(this, layout, x + 16f, y + (h + layout.height) / 2f)
            end()
        }
    }

    override fun close() {
        modal.close()
        pending?.cancel(true)
        worker.shutdownNow()
        requests.clear()
    }
}
