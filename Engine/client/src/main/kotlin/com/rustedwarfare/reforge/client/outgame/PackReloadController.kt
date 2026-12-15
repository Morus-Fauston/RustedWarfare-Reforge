package com.rustedwarfare.reforge.client.outgame

import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.session.validateSandboxPack
import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Files
import java.nio.file.Path

/** Publishes settings and a possible launch only for this request on the menu thread. */
internal class PackReloadController(
    private val state: ContentPackSelectionSession,
    private val defaultRoot: Path,
    private val save: (List<LoadedContentPack>) -> Unit = {},
    private val editable: () -> Boolean,
) {
    private var generation: Long? = null
    private var onLaunch: (() -> Unit)? = null
    val pending get() = generation != null

    fun request(paths: List<Path>, launch: ((TestScenarioChoice) -> Unit)? = null): Boolean {
        if (!editable() || state.busy || pending || paths.isEmpty()) return false
        var prepared: TestScenarioChoice? = null
        state.reload(paths, save = ::persist) { choice ->
            check(choice.content.packages.none { it.id == DefaultBaseContentPack.ID }) { "reserved" }
            if (launch != null) prepared = validateSandboxPack(sandboxRoot(choice), choice)
        }
        generation = state.reloadGeneration
        // Future.get in poll establishes visibility. A cancelled worker only owns its local scene.
        onLaunch = { if (launch != null) launch(checkNotNull(prepared)) }
        return true
    }

    fun cancel(): Boolean {
        if (!pending || !state.reloading || generation != state.reloadGeneration) return false
        state.cancel()
        finish()
        return true
    }

    private fun persist(packs: List<LoadedContentPack>) {
        check(editable()) { "cancelled" }
        try {
            save(packs)
        } catch (failure: Exception) {
            throw IllegalStateException("saveFailed", failure)
        }
    }

    fun clear(): Boolean {
        if (!editable() || state.busy || pending) return false
        try {
            persist(emptyList())
        } catch (failure: IllegalStateException) {
            state.rejectReload(failure.message ?: "saveFailed")
            return false
        }
        state.disableAll()
        return true
    }

    private fun sandboxRoot(choice: ContentPackChoice): Path {
        choice.content.openingPack?.let { return it.root }
        choice.content.packages.firstOrNull { Files.isDirectory(it.root.resolve("maps")) }?.let { return it.root }
        val root = defaultRoot.toAbsolutePath().normalize()
        val parent = root.parent ?: return root
        val inputs = when {
            root.fileName.toString() == DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH -> parent
            parent.fileName?.toString() == "phase-six-a-sandbox" -> parent.parent ?: return root
            else -> return root
        }
        // Both desktop distributions stage the controlled map as a sibling of the core package.
        val desktop = inputs.resolve("author-naval-chain/json")
        if (Files.isRegularFile(desktop.resolve("maps/p001-controlled.tmx"))) return desktop
        if (inputs.fileName?.toString() == "default-base-pack") {
            return inputs.resolveSibling("owned-sandbox-v1").resolve(DefaultBaseContentPack.LEGACY_ANDROID_ASSET_SUBPATH)
        }
        val engine = generateSequence(inputs) { it.parent }.firstOrNull { it.fileName?.toString() == "Engine" }
        return engine?.resolve("pc/src/main/resources/phase4") ?: root
    }

    fun finish(publish: (List<LoadedContentPack>) -> Unit = {}) {
        val expected = generation ?: return
        if (state.busy) return
        val launch = onLaunch
        generation = null
        onLaunch = null
        if (!editable() || expected != state.reloadGeneration || state.reloadError != null) return
        publish(state.enabledPackages)
        launch?.invoke()
    }

    fun summary(): String {
        val text = PackReloadStrings
        if (state.busy) return text["busy"]
        val active = state.composition
        val issues = state.lastReport?.issues.orEmpty()
        val lines = mutableListOf<String>()
        if (state.reloadError != null) {
            val first = issues.firstOrNull { it.severity == PackSeverity.ERROR || it.severity == PackSeverity.UNSUPPORTED }
            val reason = when (val error = state.reloadError) {
                "reserved", "saveFailed", "cancelled" -> text[error]
                else -> first?.let { describe(it) } ?: text["invalid"]
            }
            lines += if (state.reloadError == "cancelled") reason else text["kept"] + "  " + reason
            lines += when {
                first?.field == "dependencies" -> text["missing"]
                first?.otherPackId != null -> text["resolve"]
                else -> text["hint"]
            }
            if (active != null) lines += text["fingerprint"] + "  " + active.fingerprint.take(12)
            issues.filter { it !== first }.forEach { lines += describe(it) }
        }
        if (active != null) {
            lines += text["order"] + "  " + active.packages.joinToString(" > ") { it.id }
            val unit = state.selectedUnitId
            val source = active.provenance[unit]
            if (source != null) lines += text["source"] + "  $unit / " + source.packageId +
                "    " + text["fingerprint"] + "  " + active.fingerprint.take(12)
            lines += text["chosen"] + "  " + state.enabledPackages.joinToString(" > ") { it.id }
            if (state.reloadError == null) issues.forEach { lines += describe(it) }
            active.provenance.filterKeys { it != unit }.forEach { (id, owner) ->
                lines += text["source"] + "  $id / " + owner.packageId
            }
        }
        return lines.joinToString("\n").ifEmpty { text["empty"] }
    }

    private fun describe(issue: PackIssue): String {
        val key = when (issue.severity) {
            PackSeverity.WARNING -> "warn"
            PackSeverity.UNSUPPORTED -> "unsupported"
            PackSeverity.SKIPPED_DOWNSTREAM -> "skipped"
            PackSeverity.ERROR -> if (issue.otherPackId == null) "error" else "conflict"
        }
        val field = listOfNotNull(issue.section, issue.field).joinToString(".")
        val file = issue.file + (issue.line?.let { ":$it" } ?: "")
        return listOfNotNull(PackReloadStrings[key], issue.packId, issue.otherPackId, file, field,
            issue.code?.name?.takeUnless { key == "conflict" && it == "IDENTITY_CONFLICT" },
            issue.reference?.takeIf { it != issue.otherPackId && it.length <= 80 && !it.any(Char::isISOControl) })
            .joinToString("  ")
    }
}
