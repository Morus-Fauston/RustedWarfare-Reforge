package com.rustedwarfare.reforge.client.diagnostics
import com.rustedwarfare.reforge.core.content.CoreModCatalog

import com.badlogic.gdx.Gdx
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.core.content.PackReport
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal object OfflineDiagnosticSummaryBuilder {
    fun build(
        env: BootstrapScreen.Environment, resources: List<String>, content: List<String>,
        compatibility: String, recovery: Boolean, tail: String,
    ): String = RotatingAppLogWriter.redact(buildString {
        appendLine("${ReforgeVersion.PROJECT_TITLE} ${ReforgeVersion.DISPLAY_VERSION}")
        appendLine("OS=${env.osVersion} device=${env.deviceModel} chip=${env.socModel}")
        appendLine("resources=${resources.joinToString()}")
        appendLine("content=${content.joinToString()}")
        appendLine("compatibility=$compatibility recovery=$recovery")
        append("recent:\n$tail")
    })
}

internal class OfflineDiagnostics(private val screen: BootstrapScreen) : AutoCloseable {
    private val writer = screen.userSettingsStore?.let { RotatingAppLogWriter(it.file.toAbsolutePath().parent) }
    private var recovery = false
    private var activeGrade = "PERFECT"
    private var lastReport: PackReport? = null
    private var lastError: String? = null
    private var playing = false
    var clipboard: (String) -> Unit = { Gdx.app.clipboard.contents = it }

    fun start() {
        val env = screen.environment
        event("start ${ReforgeVersion.DISPLAY_VERSION} OS=${env.osVersion} device=${env.deviceModel} chip=${env.socModel}")
        screen.userSettingsStore?.lastLoadWarning?.let { event(it) }
    }

    fun recovered(count: Int) {
        recovery = true
        event("safe recovery, suspended=$count")
    }

    // Called by the successful root publication callback for both a populated and an empty stack.
    fun stackPublished() {
        if (recovery) event("safe recovery complete")
        recovery = false
        val state = screen.packState
        activeGrade = state.lastReport?.takeIf { it.content === state.composition }?.compatibility?.name ?: "PERFECT"
    }

    fun event(message: String) { writer?.record(message) }

    fun failure(error: Throwable) {
        writer?.record("exception", error)
        writer?.flush()
    }

    fun observe() {
        if (writer == null) return
        val state = screen.packState
        val report = state.lastReport
        val error = state.reloadError
        if (lastError != error) {
            lastError = error
            if (error != null) event("reload failed: $error")
        }
        if (lastReport !== report) {
            lastReport = report
            if (report != null) {
                val counts = report.issues.groupingBy { it.severity }.eachCount()
                event("content=${report.effectiveOrder} ${report.compatibility} issues=$counts")
            }
        }
        val active = screen.inGameScreen.session?.isOpen == true
        if (active != playing) {
            playing = active
            event(if (active) "match started" else "match ended")
        }
    }

    fun copy(): Boolean = runCatching {
        val state = screen.packState
        val prefs = screen.effectiveSettingsStore.effective
        val base = UserSettings.BASE_RESOURCE_PACK_ID
        val selected = screen.visualState?.selection?.packs?.enabled ?: prefs.enabledResourcePacks
        val resources = selected.filterNot { it == base } + base
        val content = state.composition?.packages?.map { it.id } ?: listOf(CoreModCatalog.CORE_PACK_ID)
        val latest = if (state.reloadError != null) "BLOCKED_ERROR" else state.lastReport?.compatibility?.name
        val message = OfflineDiagnosticSummaryBuilder.build(screen.environment, resources, content,
            activeGrade, recovery, "latestAttempt=${latest ?: "none"}\n" + writer?.tail().orEmpty())
        clipboard(message)
    }.onFailure { writer?.record("clipboard failure", it) }.isSuccess

    fun openLogs(): Boolean {
        if (screen.isAndroidPlatform) return false
        val dir = writer?.directory ?: return false
        val open = screen.openLogDirectory ?: return false
        return runCatching {
            Files.createDirectories(dir)
            require(Files.isDirectory(dir, NOFOLLOW_LINKS))
            open(dir)
        }.onFailure { writer.record("folder failure", it) }.isSuccess
    }

    override fun close() {
        event("session closed")
        writer?.close()
    }
}
