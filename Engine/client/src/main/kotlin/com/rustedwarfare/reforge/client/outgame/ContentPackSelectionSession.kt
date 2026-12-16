package com.rustedwarfare.reforge.client.outgame
import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.Future
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

/** UI-thread menu state. Checks run off the render thread and never mutate a match. */
internal class ContentPackSelectionSession(
    private val read: (Path) -> ContentResult<LoadedContentPack> = ContentLoader::loadContentPack,
) : AutoCloseable {
    private val executor = Executors.newSingleThreadExecutor { job -> Thread(job, "content-pack-check").apply { isDaemon = true } }
    private var pending: Future<Result<LoadedContentPack>>? = null
    private var saveSelection: ((List<LoadedContentPack>) -> Unit)? = null
    private var loadingCore = false
    private var reloadJob: Future<Pair<Long, PackReport>>? = null
    var reloadGeneration = 0L
        private set
    var lastReport: PackReport? = null
        private set
    var reloadError: String? = null
        private set
    val reloading: Boolean get() = reloadJob != null
    private var path: Path? = null
    private var dirty = false
    private val imported = linkedMapOf<Path, LoadedContentPack>()
    private val enabledManifests = linkedSetOf<Path>()
    val packages: List<LoadedContentPack> get() = Collections.unmodifiableList(imported.values.toList())
    val enabledPackages: List<LoadedContentPack> get() = enabledManifests.mapNotNull(imported::get)
    var composition: LoadedContentSet? = null
        private set
    var compositionError: String? = null
        private set
    var checked: LoadedContentPack? = null
        private set
    var selectedUnitId: String? = null
        private set
    val enabled: Boolean get() = checked?.manifest in enabledManifests
    var error: String? = null
        private set
    val inputPath: Path? get() = path
    val busy: Boolean get() = pending != null || reloading
    val canEnable: Boolean get() = !busy && !dirty && error == null && checked != null
    val availableUnits: Set<String> get() = (if (enabledManifests.isEmpty()) checked?.units else composition?.units)
        ?.filterValues { it.fixedUnderwaterTarget == null && it.attachmentModule == null }?.keys.orEmpty()
    val canSelect: Boolean get() = !busy && !dirty && error == null && availableUnits.isNotEmpty()
    val canStart: Boolean get() = !busy && (enabledManifests.isEmpty() ||
        !dirty && error == null && composition != null && selectedUnitId in availableUnits)

    fun edit(value: Path?) {
        check(!busy) { "Cancel the current package check before editing" }
        path = value
        dirty = true
        error = null
    }

    fun fail(message: String) { dirty = true; error = message }

    fun checkPackage() {
        check(!busy) { "A package check is already running" }
        val selected = requireNotNull(path) { "Enter a local content package directory or pack.json/pack.hjson" }
        error = null
        dirty = true
        pending = executor.submit<Result<LoadedContentPack>> { runCatching {
            when (val result = read(selected)) {
                is ContentResult.Success -> result.value
                is ContentResult.Failure -> error(result.error.describe())
            }
        } }
    }

    /** Called on the menu thread. All reads and sealing belong to a disposable worker session. */
    fun reload(
        paths: List<Path> = enabledPackages.map { it.manifest },
        save: ((List<LoadedContentPack>) -> Unit)? = null,
        builtIn: Boolean = false,
        validate: ((ContentPackChoice) -> Unit)? = null,
    ) {
        val selected = selectedUnitId
        val requested = paths.toList()
        invalidateJobs()
        reloadError = null
        loadingCore = builtIn
        saveSelection = save
        val generation = reloadGeneration
        reloadJob = executor.submit<Pair<Long, PackReport>> {
            val inputs = if (!builtIn) requested else {
                check(requested.isEmpty())
                // Use the packaged manifest path only. Parse and validate every file again.
                when (val core = ContentLoader.loadBuiltInCorePack()) {
                    is ContentResult.Success -> listOf(core.value.manifest)
                    is ContentResult.Failure -> error(core.error.describe())
                }
            }
            val report = ContentLoader.diagnoseContentPacks(inputs)
            if (validate != null) report.content?.let { content ->
                val playable = content.units.filterValues { it.fixedUnderwaterTarget == null && it.attachmentModule == null }.keys
                val id = selected?.takeIf { it in playable } ?: playable.firstOrNull() ?: error("No playable unit")
                validate(ContentPackChoice(content, id))
            }
            generation to report
        }
    }

    private fun invalidateJobs() {
        saveSelection = null
        reloadGeneration++
        pending?.cancel(true)
        pending = null
        reloadJob?.cancel(true)
        reloadJob = null
    }

    internal fun publishReload(generation: Long, report: PackReport): Boolean {
        if (generation != reloadGeneration || !reloading) return false
        reloadJob = null
        val save = saveSelection
        saveSelection = null
        lastReport = report
        val next = report.content
        if (next == null) {
            reloadError = report.issues.firstOrNull {
                it.severity == PackSeverity.ERROR || it.severity == PackSeverity.UNSUPPORTED
            }?.reason ?: "Content validation failed"
            return false
        }
        if (loadingCore) {
            check(enabledManifests.isEmpty())
            reloadError = null
            return true
        }
        val byId = next.packages.associateBy { it.id }
        val ordered = report.selectedOrder.map(byId::getValue)
        val prior = checked?.id
        val roots = ordered.mapTo(mutableSetOf()) { it.root }
        val refreshed = imported.filterValues { it.id !in byId && it.root !in roots }.toMutableMap()
        ordered.associateByTo(refreshed) { it.manifest }
        save?.invoke(ordered)
        imported.clear()
        imported.putAll(refreshed)
        enabledManifests.clear()
        ordered.mapTo(enabledManifests) { it.manifest }
        checked = byId[prior] ?: ordered.first()
        path = checked?.root
        composition = next
        if (selectedUnitId !in availableUnits) selectedUnitId = availableUnits.firstOrNull()
        compositionError = null
        dirty = false
        error = null
        reloadError = null
        return true
    }

    fun poll(): Boolean {
        reloadJob?.let { job ->
            if (!job.isDone) return false
            try {
                val (generation, report) = job.get()
                publishReload(generation, report)
            } catch (failure: Exception) {
                saveSelection = null
                reloadJob = null
                val reason = if (failure is java.util.concurrent.ExecutionException) failure.cause?.message else failure.message
                rejectReload(reason ?: failure.toString())
            }
            return true
        }
        val job = pending ?: return false
        if (!job.isDone) return false
        pending = null
        try {
            val result = job.get().getOrThrow()
            check(imported.values.none { it.id == result.id && it.manifest != result.manifest }) {
                "IDENTITY_CONFLICT: ${result.manifest} / id: Duplicate checked package identity ${result.id}"
            }
            imported[result.manifest] = result
            enabledManifests.remove(result.manifest)
            checked = result
            dirty = false
            error = null
            if (enabledManifests.isEmpty()) selectedUnitId = result.units.keys.first()
            compose()
        } catch (failure: Exception) { fail(failure.message ?: failure.toString()) }
        return true
    }

    fun enable(value: Boolean) {
        if (reloading) invalidateJobs()
        if (value) check(canEnable) { "Check the package before enabling it" }
        checked?.manifest?.let { if (value) enabledManifests.add(it) else enabledManifests.remove(it) }
        compose()
    }

    fun rejectReload(reason: String) {
        lastReport = null
        reloadError = reason
    }

    fun disableAll() { invalidateJobs(); enabledManifests.clear(); compose() }

    fun selectPackage(packageId: String) {
        check(!busy) { "Cancel the current package check before changing packages" }
        checked = imported.values.single { it.id == packageId }
        path = checked!!.root
        dirty = false
        error = null
        compose()
    }

    private fun compose() {
        lastReport = null
        reloadError = null
        composition = null
        compositionError = null
        if (enabledManifests.isNotEmpty()) when (val result = ContentLoader.composeContentPacks(enabledPackages)) {
            is ContentResult.Success -> composition = result.value
            is ContentResult.Failure -> compositionError = result.error.describe()
        }
        if (selectedUnitId !in availableUnits) selectedUnitId = availableUnits.firstOrNull()
    }

    fun select(unitId: String) {
        check(canSelect) { "Check a valid package combination before selecting a unit" }
        require(unitId in availableUnits) { "Unknown package unit: $unitId" }
        selectedUnitId = unitId
    }

    fun choice(): ContentPackChoice? {
        check(canStart) { error ?: compositionError ?: "Finish checking the selected content packages" }
        if (enabledManifests.isEmpty()) return null
        return ContentPackChoice(requireNotNull(composition), requireNotNull(selectedUnitId))
    }

    fun cancel() {
        val wasReloading = reloading
        invalidateJobs()
        if (wasReloading) {
            rejectReload("cancelled")
            return
        }
        fail("Package check cancelled. Check again or disable the package.")
    }

    override fun close() { invalidateJobs(); executor.shutdownNow() }
}
