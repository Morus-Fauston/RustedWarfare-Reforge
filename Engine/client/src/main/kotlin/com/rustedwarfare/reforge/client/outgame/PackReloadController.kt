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
    var startLoading: (List<Path>) -> Boolean = { true }
    var stopLoading: () -> Unit = {}
    private var generation: Long? = null
    private var onLaunch: (() -> Unit)? = null
    val pending get() = generation != null

    fun request(paths: List<Path>, launch: ((TestScenarioChoice) -> Unit)? = null): Boolean {
        if (!editable() || state.busy || pending || paths.isEmpty()) return false
        if (!startLoading(paths)) return false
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

    private var keepPage: (() -> Boolean)? = null
    val rebuilding get() = pending && keepPage != null

    fun requestFree(
        paths: List<Path>,
        config: SkirmishLaunchConfig,
        original: Path?,
        stillHere: () -> Boolean,
        launch: (ContentPackChoice, SkirmishLaunchConfig) -> Unit,
    ): Boolean {
        if (!config.isFreeSandbox || !editable() || !stillHere() || state.busy || pending) return false
        val coreOnly = paths.isEmpty()
        if (coreOnly && state.enabledPackages.isNotEmpty()) return false
        if (!coreOnly && !startLoading(paths)) return false
        var prepared: ContentPackChoice? = null
        val publish: (List<LoadedContentPack>) -> Unit = { packs ->
            check(stillHere()) { "cancelled" }
            persist(packs)
        }
        state.reload(paths, save = if (coreOnly) null else publish, builtIn = coreOnly) { choice ->
            check(coreOnly || choice.content.packages.none { it.id == DefaultBaseContentPack.ID }) { "reserved" }
            validateFreeSandbox(config, choice, original)
            prepared = choice
        }
        generation = state.reloadGeneration
        keepPage = stillHere
        onLaunch = { if (stillHere()) launch(checkNotNull(prepared), config) }
        return true
    }

    fun cancelIfLeft() {
        if (keepPage?.invoke() == false) cancel()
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
        stopLoading()
        val launch = onLaunch
        generation = null
        keepPage = null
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
                "reserved", "saveFailed", "cancelled", "invalid" -> text[error]
                else -> first?.let { describe(it) } ?: failureDetail()
            }
            lines += if (state.reloadError == "cancelled") reason else text["kept"] + "  " + reason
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
        val text = PackReloadStrings
        val ownerConflict = issue.reason.startsWith("Duplicate unit must explicitly replace")
        val peer = if (ownerConflict || issue.severity == PackSeverity.WARNING) "owner" else "other"
        val title = listOfNotNull(text[key], text["incoming"] + " " + issue.packId,
            issue.otherPackId?.let { text[peer] + " " + it },
            issue.winningSourcePackId?.let { text["winner"] + " " + it },
            file, field, issue.reference?.takeUnless { it == issue.otherPackId }?.let(::safe)).joinToString("  ")
        val reason = if (ownerConflict) text["duplicate"] else safe(issue.reason)
        val advice = if (ownerConflict) text["replaceHint"] else safe(issue.suggestion)
        return title + "\n" + text["reason"] + "  " + reason + "\n" + text["suggest"] + "  " + advice
    }

    fun failureDetail(): String {
        val text = PackReloadStrings
        val raw = state.reloadError ?: return ""
        if (raw in listOf("invalid", "reserved", "saveFailed", "cancelled")) return text[raw]
        val reason = when {
            raw == "Select a sandbox map" -> text["mapMissing"]
            raw.startsWith("TMX file not found") -> text["missingMap"]
            raw.contains("; reason=") -> {
                val cause = safe(raw.substringAfter("; reason="))
                raw.substringBefore(';').removePrefix("code=") + "  " + cause
            }
            else -> safe(raw)
        }
        return text["preflight"] + "  " + text["reason"] + "  " + reason + "\n" + text["suggest"] + "  " + text["invalid"]
    }

    private fun safe(raw: String) = safePackDetail(raw)

    companion object {
        internal fun safePackDetail(raw: String): String {
            val clean = raw.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
            val path = absolute.find(clean)
            val detail = if (path == null) clean else clean.take(path.range.first) + "[" + PackReloadStrings["hiddenPath"] + "]"
            return detail.take(512)
        }

        private val absolute = Regex("""(?i)(?:file:|[a-z]:[\\/]|\\\\|(?<![\w.])/|(?:users|home)[\\/])""")
    }
}
