package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.Gdx
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*

/**
 * 深模块：封装资源包与内容包双栏投影、排序/启停/选项持久化、启动对账以及原版游戏目录探测。
 * 属于 ENG-P024-006 对 [BootstrapScreen] 的深模块拆解产物。
 */
internal class PackSettingsController(
    private val userSettingsStore: UserSettingsStore?,
    private val effectiveSettingsStoreProvider: () -> UserSettingsStore,
    private val visualSettings: VisualAssetSettings?,
    private val visualState: VisualAssetSettingsSession?,
    private val packState: ContentPackSelectionSession,
    private val initialRoot: Path,
    private val initialContent: Boolean,
    private val initialUiThemePacks: List<Path>,
    private val testScenes: TestScenarioMenu,
    private val skirmishMapState: SkirmishMapSelectionState,
    private val skirmishLobbyState: SkirmishLobbyState,
    private val freeSandboxLobbyState: SkirmishLobbyState,
    private val launch: SandboxLaunchState,
    private val outGameShell: OutGameShellModule,
    private val inGameScreen: InGameMatchScreen,
    private val getLobbyExplicitMapChosen: () -> Boolean,
    private val setCustomRootText: (String) -> Unit,
    private val onSetBuiltInTheme: (BuiltInUiThemeId, Boolean) -> Unit,
    private val onRefreshLiveUiTheme: () -> Unit,
    private val onApplyPreparedUiTheme: (PreparedVisualAssets) -> Unit,
    private val onResetContentQualification: () -> Unit,
    private val onClearLoadErrorAndRefreshHud: () -> Unit,
    private val onInvalidateAndRefreshHud: () -> Unit,
) {
    private var pendingStartupPackReconcile = false
    private fun canEditPacks() = launch.canEdit && !inGameScreen.inMatchSettingsOpen &&
        (!outGameShell.screensInitialized || !outGameShell.settingsScreen.inMatchMode)

    private val journal by lazy { ModLoadJournal(effectiveSettingsStoreProvider().file.toAbsolutePath().parent) }
    private var recoverySelection: List<String>? = null
    val reload = PackReloadController(packState, initialRoot, ::saveStack, ::canEditPacks).also {
        it.startLoading = ::startLoading
        it.stopLoading = ::stopLoading
    }

    private fun startLoading(paths: List<Path>): Boolean {
        val known = effectiveSettingsStoreProvider().effective.knownContentPackPaths
        return try {
            val entries = paths.map { path ->
                val loaded = packState.packages.firstOrNull { it.root == path || it.manifest == path }
                val id = loaded?.id ?: known.entries.firstOrNull {
                    runCatching { Paths.get(it.value).toAbsolutePath().normalize() == path }.getOrDefault(false)
                }?.key ?: path.fileName.toString()
                val title = LocalizedMetadata.contentPackName(id, loaded?.name ?: id, path)
                ModLoadJournal.Item(id, title, path.toString())
            }
            journal.begin(entries)
            true
        } catch (_: Exception) {
            packState.rejectReload("saveFailed")
            false
        }
    }

    fun stopLoading() {
        // Recovery also gets this callback on cancellation, load errors and disposal.
        if (recoverySelection != null) return
        try { journal.finish() } catch (_: java.io.IOException) { packState.rejectReload("saveFailed") }
    }

    fun recoverInterrupted(): List<ModLoadJournal.Item>? {
        val interrupted = journal.consume() ?: return null
        val ids = selectedIds()
        recoverySelection = ids
        return interrupted.items.ifEmpty { ids.map { ModLoadJournal.Item(it, it, "") } }
    }

    private fun saveStack(packs: List<com.rustedwarfare.reforge.core.content.LoadedContentPack>) {
        val store = effectiveSettingsStoreProvider()
        val paths = packs.associate { it.id to it.root.toString() }
        val ids = paths.keys.toList() + DefaultBaseContentPack.ID
        val current = store.effective
        if (current.enabledContentPacks == ids && paths.all { current.knownContentPackPaths[it.key] == it.value }) return
        check(store.cliOverrides.enabledContentPacks == null || current.enabledContentPacks == ids)
        store.update { settings ->
            settings.copy(knownContentPackPaths = settings.knownContentPackPaths + paths, enabledContentPacks = ids)
        }
    }

    fun cancelReload() {
        if (canEditPacks() && reload.cancel()) {
            if (outGameShell.screensInitialized) outGameShell.settingsScreen.refreshPackLists()
            onInvalidateAndRefreshHud()
        }
    }

    private var pathError = false

    fun contentNotice(): Pair<String, Boolean> = when {
        pathError -> PackReloadStrings["invalid"] to true
        packState.error != null || packState.compositionError != null -> PackReloadStrings["hint"] to true
        recoverySelection != null && !packState.busy && packState.reloadError == null ->
            UiStrings.get("recovery.hint") to false
        else -> reload.summary() to (packState.reloadError != null)
    }

    fun pollContent(evidence: ClientEvidence) {
        if (!reload.pending) return
        reload.cancelIfLeft()
        if (!reload.pending) return
        if (!canEditPacks() && packState.reloading) packState.cancel()
        if (packState.poll() || !packState.busy) onContentPackPanelChanged(evidence)
    }

    fun currentOriginalDirectory(): Path? {
        val explicit = visualState?.selection?.originalDirectory ?: visualSettings?.initialSelection?.originalDirectory
        if (explicit != null && Files.isDirectory(explicit)) {
            return explicit
        }
        if (Gdx.app != null && userSettingsStore != null) {
            discoveredSteamOriginalDir?.let { return it }
        }
        return explicit
    }

    fun currentUserMapsDirectory(): Path? =
        userSettingsStore?.file?.parent?.resolve("maps")

    fun syncOutGameMapCatalogDirectories() {
        val origDir = currentOriginalDirectory()
        visualState?.ensureOriginalDirectoryIfMissing(origDir)
        OutGameMapCatalog.configureDirectories(origDir, currentUserMapsDirectory())
        if (!getLobbyExplicitMapChosen() && skirmishMapState.selected == null && skirmishMapState.selectedCatalog == null) {
            val catalogEntries = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH)
            val realDefault = catalogEntries.firstOrNull() ?: return
            if (catalogEntries.none { it.id == skirmishLobbyState.selectedMap.id }) {
                skirmishLobbyState.selectMapEntry(realDefault)
                if (outGameShell.screensInitialized) outGameShell.skirmishLobbyScreen.syncControlsFromState()
            }
            val freeSandboxEntries = OutGameMapCatalog.entries(MapPickerFilter.FREE_SANDBOX)
            if (freeSandboxEntries.none { it.id == freeSandboxLobbyState.selectedMap.id }) {
                freeSandboxLobbyState.selectMapEntry(freeSandboxEntries.firstOrNull() ?: realDefault)
                if (outGameShell.screensInitialized) outGameShell.testAndSandboxScreen.syncControlsFromState()
            }
        }
    }

    fun buildSettingsResourcePackEntries(): List<DualColumnPackEntry> {
        val lang = UiStrings.currentLanguage
        val eff = effectiveSettingsStoreProvider().effective
        val sessionRowsById = visualState?.rows.orEmpty().associateBy { it.id }
        val nonBaseSavedEnabled = eff.enabledResourcePacks.filter {
            it != UserSettings.BASE_RESOURCE_PACK_ID && !it.startsWith("ui-theme:")
        }
        val sessionEnabled = visualState?.selection?.packs?.enabled.orEmpty().filter {
            it != UserSettings.BASE_RESOURCE_PACK_ID && !it.startsWith("ui-theme:")
        }
        val mergedUserEnabled = (nonBaseSavedEnabled + sessionEnabled).distinct()

        fun formatOptionsSummary(packId: String, options: List<ResourcePackOption>): String? {
            if (options.isEmpty()) return null
            val activeMap = eff.optionsForPack(packId)
            return options.joinToString(" · ") { opt ->
                "${opt.localizedLabel(lang)}：${opt.localizedValueLabel(activeMap[opt.id], lang)}"
            }
        }

        val result = ArrayList<DualColumnPackEntry>()
        for (id in mergedUserEnabled) {
            val row = sessionRowsById[id]
            val meta = row?.metadata
            val packOpts = meta?.options.orEmpty()
            val title = if (meta != null) {
                LocalizedMetadata.resourcePackName(meta, lang)
            } else if (id == VisualAssetSource.ORIGINAL.resourcePackId) {
                if (lang == UiLanguage.ZH) "本地原版表现资源包" else "Local Original Visual & Sound Pack"
            } else {
                id
            }
            val baseSub = if (meta != null) LocalizedMetadata.resourcePackDescription(meta, lang) else id
            val optSummary = formatOptionsSummary(id, packOpts)
            val sub = if (optSummary != null) "$baseSub · $optSummary" else baseSub
            result += DualColumnPackEntry(
                id = id, title = title, subtitle = sub, enabled = true, lockedBottom = false,
                canReorder = true, canDisable = true, canEnable = row?.canEnable ?: true,
                badgeStyle = if (id == VisualAssetSource.ORIGINAL.resourcePackId) PackIconBadgeStyle.ORIGINAL_RESOURCE else PackIconBadgeStyle.CUSTOM_RESOURCE,
                customIconPath = row?.icon?.path, errorText = row?.error, options = packOpts,
            )
        }

        val baseRow = sessionRowsById[UserSettings.BASE_RESOURCE_PACK_ID]
        val baseMeta = baseRow?.metadata ?: BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER)
        val baseOptSummary = formatOptionsSummary(UserSettings.BASE_RESOURCE_PACK_ID, baseMeta.options)
        val baseDesc = LocalizedMetadata.resourcePackDescription(baseMeta, lang)
        result += DualColumnPackEntry(
            id = UserSettings.BASE_RESOURCE_PACK_ID,
            title = LocalizedMetadata.resourcePackName(baseMeta, lang),
            subtitle = if (baseOptSummary != null) "$baseDesc · $baseOptSummary" else baseDesc,
            enabled = true, lockedBottom = true, canReorder = false, canDisable = false, canEnable = false,
            badgeStyle = PackIconBadgeStyle.BASE_RESOURCE, options = baseMeta.options,
        )

        val hasValidOriginalDir = currentOriginalDirectory()?.let { Files.isDirectory(it) } == true
        for (row in sessionRowsById.values) {
            if (row.id != UserSettings.BASE_RESOURCE_PACK_ID && row.id !in mergedUserEnabled) {
                val meta = row.metadata
                val isOrigRow = row.id == VisualAssetSource.ORIGINAL.resourcePackId
                val title = if (meta != null) {
                    LocalizedMetadata.resourcePackName(meta, lang)
                } else if (isOrigRow) {
                    if (lang == UiLanguage.ZH) "本地原版表现资源包" else "Local Original Visual & Sound Pack"
                } else {
                    row.id
                }
                val sub = if (isOrigRow && !hasValidOriginalDir) {
                    if (lang == UiLanguage.ZH) "未检测到本地原版安装目录" else "Local original game directory not detected"
                } else if (meta != null) {
                    LocalizedMetadata.resourcePackDescription(meta, lang)
                } else if (isOrigRow) {
                    if (lang == UiLanguage.ZH) "原版贴图与音效提取包" else "Extracted original sprites & sounds"
                } else {
                    row.id
                }
                result += DualColumnPackEntry(
                    id = row.id, title = title, subtitle = sub, enabled = false, lockedBottom = false,
                    canEnable = row.canEnable && (!isOrigRow || hasValidOriginalDir),
                    badgeStyle = if (isOrigRow) PackIconBadgeStyle.ORIGINAL_RESOURCE else PackIconBadgeStyle.CUSTOM_RESOURCE,
                    customIconPath = row.icon?.path, errorText = row.error, options = meta?.options.orEmpty(),
                )
            }
        }
        return result
    }

    fun setSettingsResourcePackOption(packId: String, optionId: String, value: String) {
        val inMatchSettingsOpen = inGameScreen.inMatchSettingsOpen
        val store = effectiveSettingsStoreProvider()
        if (packId == UserSettings.BASE_RESOURCE_PACK_ID && optionId == UserSettings.BASE_THEME_OPTION_ID) {
            store.update { it.withPackOption(packId, optionId, value) }
            onSetBuiltInTheme(BuiltInUiThemeId.fromCodeOrDefault(value), false)
            return
        }
        val rowMeta = visualState?.rows?.firstOrNull { it.id == packId }?.metadata
        val optionMeta = rowMeta?.options?.firstOrNull { it.id == optionId }
        if (inMatchSettingsOpen && optionMeta?.affectsMediaAssets == true) return
        val vs = visualState
        if (vs != null && !inMatchSettingsOpen && packId in vs.selection.packs.enabled) {
            vs.cancelPreviewIfRunning()
            if (vs.busy && optionMeta?.affectsMediaAssets == true) return
        }
        val updated = store.update { it.withPackOption(packId, optionId, value) }
        if (vs != null) {
            if (!vs.busy && !inMatchSettingsOpen && packId in vs.selection.packs.enabled) {
                runCatching {
                    vs.setPackOption(packId, optionId, value)
                    vs.apply(testScenes.choice?.content ?: packState.choice())
                }
            } else {
                vs.syncPackOptions(updated.allEffectivePackOptions())
            }
        }
        onRefreshLiveUiTheme()
        onInvalidateAndRefreshHud()
    }

    fun resetSettingsResourcePackOptions(packId: String) {
        val inMatchSettingsOpen = inGameScreen.inMatchSettingsOpen
        val store = effectiveSettingsStoreProvider()
        if (packId == UserSettings.BASE_RESOURCE_PACK_ID) {
            store.update { it.resetPackOptions(packId) }
            onSetBuiltInTheme(BuiltInUiThemeId.DARK, false)
            return
        }
        val rowMeta = visualState?.rows?.firstOrNull { it.id == packId }?.metadata
        val vs = visualState
        if (vs != null && !inMatchSettingsOpen && packId in vs.selection.packs.enabled) {
            vs.cancelPreviewIfRunning()
            if (vs.busy && rowMeta?.options?.any { it.affectsMediaAssets } == true) return
        }
        val updated = if (inMatchSettingsOpen && rowMeta != null) {
            store.update { cur ->
                var acc = cur
                for (opt in rowMeta.options) {
                    if (!opt.affectsMediaAssets) acc = acc.withPackOption(packId, opt.id, opt.defaultValue)
                }
                acc
            }
        } else {
            store.update { it.resetPackOptions(packId) }
        }
        if (vs != null) {
            vs.syncPackOptions(updated.allEffectivePackOptions())
            if (!vs.busy && !inMatchSettingsOpen && packId in vs.selection.packs.enabled) {
                runCatching { vs.apply(testScenes.choice?.content ?: packState.choice()) }
            }
        }
        onRefreshLiveUiTheme()
        onInvalidateAndRefreshHud()
    }

    fun moveSettingsResourcePack(packId: String, delta: Int) {
        if (inGameScreen.inMatchSettingsOpen || packId == UserSettings.BASE_RESOURCE_PACK_ID) return
        val vs = visualState
        if (!packId.startsWith("ui-theme:") && vs != null) {
            vs.cancelPreviewIfRunning()
            if (vs.busy || packId !in vs.selection.packs.enabled) return
            val moved = runCatching {
                vs.movePack(packId, delta)
                vs.apply(testScenes.choice?.content ?: packState.choice())
                true
            }.getOrDefault(false)
            if (!moved) return
        }
        effectiveSettingsStoreProvider().update { cur ->
            val list = cur.enabledResourcePacks.filter { it != UserSettings.BASE_RESOURCE_PACK_ID }.toMutableList()
            val idx = list.indexOf(packId)
            val target = idx + delta
            if (idx >= 0 && target in list.indices) {
                Collections.swap(list, idx, target)
            }
            cur.copy(enabledResourcePacks = list + UserSettings.BASE_RESOURCE_PACK_ID)
        }
        onInvalidateAndRefreshHud()
    }

    fun reconcileSavedResourcePacksOnStartup() {
        val vs = visualState ?: return
        if (vs.selection.temporary) {
            pendingStartupPackReconcile = false
            return
        }
        val origDir = currentOriginalDirectory()
        vs.ensureOriginalDirectoryIfMissing(origDir)
        val origPackId = VisualAssetSource.ORIGINAL.resourcePackId
        val store = effectiveSettingsStoreProvider()
        val savedWantsOriginal = origPackId in store.effective.enabledResourcePacks
        val sessionHasOriginal = origPackId in vs.selection.packs.enabled
        if (!savedWantsOriginal || sessionHasOriginal) {
            pendingStartupPackReconcile = false
            return
        }
        if (origDir != null && Files.isDirectory(origDir)) {
            vs.cancelPreviewIfRunning()
            if (vs.busy) {
                pendingStartupPackReconcile = true
                return
            }
            pendingStartupPackReconcile = false
            runCatching {
                vs.ensureOriginalDirectoryIfMissing(origDir)
                vs.setEnabled(origPackId, true)
                vs.apply(testScenes.choice?.content ?: packState.choice())
            }.onFailure {
                store.update { cur ->
                    cur.copy(enabledResourcePacks = cur.enabledResourcePacks.filter { it != origPackId })
                }
            }
        } else {
            pendingStartupPackReconcile = false
            store.update { cur ->
                cur.copy(enabledResourcePacks = cur.enabledResourcePacks.filter { it != origPackId })
            }
        }
    }

    fun setSettingsResourcePackEnabled(packId: String, enabled: Boolean) {
        if (inGameScreen.inMatchSettingsOpen || packId == UserSettings.BASE_RESOURCE_PACK_ID) return
        if (packId.startsWith("ui-theme:")) {
            if (enabled) {
                val nextTheme = BuiltInUiThemeId.fromCodeOrDefault(packId.removePrefix("ui-theme:"), BuiltInUiThemeId.DARK)
                onSetBuiltInTheme(nextTheme, true)
            } else {
                onSetBuiltInTheme(BuiltInUiThemeId.DARK, true)
            }
            return
        }
        val vs = visualState
        if (vs != null) {
            vs.cancelPreviewIfRunning()
            if (vs.busy) return
            vs.ensureOriginalDirectoryIfMissing(currentOriginalDirectory())
            val row = vs.rows.firstOrNull { it.id == packId }
            if (row != null && (!enabled || row.canEnable)) {
                val ok = runCatching {
                    vs.setEnabled(packId, enabled)
                    vs.apply(testScenes.choice?.content ?: packState.choice())
                    true
                }.getOrDefault(false)
                if (!ok && enabled) return
            } else if (enabled) {
                return
            }
        }
        effectiveSettingsStoreProvider().update { cur ->
            val filtered = cur.enabledResourcePacks.filter { it != UserSettings.BASE_RESOURCE_PACK_ID && it != packId }
            val next = if (enabled) listOf(packId) + filtered else filtered
            cur.copy(enabledResourcePacks = next + UserSettings.BASE_RESOURCE_PACK_ID)
        }
        onInvalidateAndRefreshHud()
    }

    fun importResourcePackPath(rawPath: String) {
        val vs = visualState ?: return
        vs.cancelPreviewIfRunning()
        if (!vs.busy) {
            runCatching { vs.importImagePack(Paths.get(rawPath)) }
                .onFailure { vs.reportImportError(it.message ?: it.toString()) }
        }
    }

    fun extractOriginalResourcePath(rawPath: String) {
        val vs = visualState ?: return
        vs.cancelPreviewIfRunning()
        if (!vs.busy) {
            runCatching {
                if (vs.supportsOriginalResourceExtraction) vs.extractOriginalResources(Paths.get(rawPath))
                else vs.extractOriginalImages(Paths.get(rawPath))
            }.onFailure { vs.reportImportError(it.message ?: it.toString()) }
        }
    }

    fun importContentPackPath(rawPath: String) {
        if (!canEditPacks() || packState.busy) return
        val path = runCatching { Paths.get(rawPath).toAbsolutePath().normalize() }.getOrNull()
        pathError = path == null || rawPath.isBlank()
        if (pathError || path == null) return
        val root = if (Files.isRegularFile(path)) path.parent else path
        val existing = selectedPaths(selectedIds()) ?: return
        reload.request(listOf(path) + existing.filter { it != root })
    }

    fun onVisualPanelChanged(state: VisualAssetSettingsSession, evidence: ClientEvidence) {
        val store = effectiveSettingsStoreProvider()
        state.syncPackOptions(store.effective.allEffectivePackOptions())
        if (pendingStartupPackReconcile && !state.busy) {
            reconcileSavedResourcePacksOnStartup()
        }
        if (!state.busy && state.error == null && !state.selection.temporary) {
            val sessionNonBase = state.selection.packs.enabled.filter { it != UserSettings.BASE_RESOURCE_PACK_ID }
            val nextSaved = sessionNonBase + UserSettings.BASE_RESOURCE_PACK_ID
            val rowPaths = LinkedHashMap(store.effective.knownResourcePackPaths)
            for (row in state.rows) {
                val manifestPath = row.manifest?.toString() ?: continue
                if (row.id != UserSettings.BASE_RESOURCE_PACK_ID) rowPaths[row.id] = manifestPath
            }
            if (store.effective.enabledResourcePacks != nextSaved || store.effective.knownResourcePackPaths != rowPaths) {
                store.update { it.copy(enabledResourcePacks = nextSaved, knownResourcePackPaths = rowPaths) }
            }
        }
        evidence.recordVisualAssetMenu(state)
        syncOutGameMapCatalogDirectories()
        if (initialUiThemePacks.isEmpty()) {
            val prepared = state.latestPreparedAssets
            if (prepared != null) {
                onApplyPreparedUiTheme(prepared)
            } else {
                onRefreshLiveUiTheme()
            }
        }
        if (outGameShell.screensInitialized) outGameShell.settingsScreen.refreshPackLists()
        onClearLoadErrorAndRefreshHud()
    }

    private fun publishModOptions() {
        val content = packState.composition
        OutGameMapCatalog.mountContent(content)
        val choices = content?.units.orEmpty().filterValues { it.isPickableStartingUnit }
        for (state in listOf(skirmishLobbyState, freeSandboxLobbyState)) {
            state.customStartingOptions = choices.takeIf { content != null }
            if (state.moreRules.startingUnitId != null && state.moreRules.startingUnitId !in choices) state.moreRules = state.moreRules.copy(startingUnitId = null)
            val selected = state.selectedMap
            if (selected.id.startsWith("modmap:") && content?.packages.orEmpty().none {
                    selected.tmxPath in it.modInfo?.maps.orEmpty()
                }) {
                skirmishMapState.clear()
                state.selectMapEntry(OutGameMapCatalog.defaultEntry())
            }
        }
    }

    fun onContentPackPanelChanged(evidence: ClientEvidence) {
        publishModOptions()
        if (reload.pending) {
            reload.finish { packs ->
                recoverySelection = null
                stopLoading()
                packs.firstOrNull()?.let { selectRoot(it.root) }
            }
        } else if (!packState.busy && packState.error == null) {
            packState.checked?.let { pack ->
                runCatching {
                    effectiveSettingsStoreProvider().update {
                        it.copy(knownContentPackPaths = it.knownContentPackPaths + (pack.id to pack.root.toString()))
                    }
                }.onFailure { packState.rejectReload("saveFailed") }
            }
        }
        if (outGameShell.screensInitialized) outGameShell.settingsScreen.refreshPackLists()
        evidence.record("content-pack-menu") {
            mapOf(
                "busy" to packState.busy,
                "enabled" to packState.enabled, "canEnable" to packState.canEnable, "canStart" to packState.canStart,
                "input" to packState.inputPath?.toString(), "checkedId" to packState.checked?.id,
                "unitId" to packState.selectedUnitId, "availableUnits" to packState.availableUnits.toList(), "error" to packState.error,
                "fingerprint" to packState.composition?.fingerprint, "reloadError" to packState.reloadError,
                "enabledIds" to packState.enabledPackages.map { it.id }, "compositionError" to packState.compositionError,
                "effectiveSources" to packState.composition?.provenance?.mapValues { (_, origin) ->
                    mapOf(
                        "packageId" to origin.packageId, "entryPath" to origin.entryPath.toString(),
                        "replacedPackageIds" to origin.replacedPackageIds,
                    )
                },
            )
        }
        onClearLoadErrorAndRefreshHud()
    }

    fun pollVisualStateForTest(): Boolean {
        val vs = visualState ?: return false
        val changed = vs.poll()
        if (changed) {
            val store = effectiveSettingsStoreProvider()
            vs.syncPackOptions(store.effective.allEffectivePackOptions())
            if (pendingStartupPackReconcile && !vs.busy) {
                reconcileSavedResourcePacksOnStartup()
            }
            if (!vs.busy && vs.error == null && !vs.selection.temporary) {
                val sessionNonBase = vs.selection.packs.enabled.filter { it != UserSettings.BASE_RESOURCE_PACK_ID }
                val nextSaved = sessionNonBase + UserSettings.BASE_RESOURCE_PACK_ID
                val rowPaths = LinkedHashMap(store.effective.knownResourcePackPaths)
                for (row in vs.rows) {
                    val manifestPath = row.manifest?.toString() ?: continue
                    if (row.id != UserSettings.BASE_RESOURCE_PACK_ID) rowPaths[row.id] = manifestPath
                }
                if (store.effective.enabledResourcePacks != nextSaved || store.effective.knownResourcePackPaths != rowPaths) {
                    store.update { it.copy(enabledResourcePacks = nextSaved, knownResourcePackPaths = rowPaths) }
                }
            }
        }
        return changed
    }

    fun buildSettingsContentPackEntries(): List<DualColumnPackEntry> {
        if (outGameShell.screensInitialized) {
            outGameShell.settingsScreen.contentPackManager.allowEmptyReload = recoverySelection != null
        }
        val lang = UiStrings.currentLanguage
        val eff = effectiveSettingsStoreProvider().effective
        val baseId = DefaultBaseContentPack.ID
        val sixAId = "phase-six-a.json"
        val sixARoot = resolveSixAPackRoot()
        val checkedById = packState.packages.associateBy { it.id }
        val allKnownNonBase = LinkedHashSet<String>().apply {
            eff.enabledContentPacks.filter { it != baseId }.forEach(::add)
            checkedById.keys.filter { it != baseId }.forEach(::add)
            eff.knownContentPackPaths.keys.filter { it != baseId }.forEach(::add)
            if (sixARoot != null) add(sixAId)
        }
        val enabledSet = selectedIds().toSet()
        val result = ArrayList<DualColumnPackEntry>()
        for (id in enabledSet) {
            if (id == baseId) continue
            val pkg = checkedById[id]
            val root = pkg?.root ?: eff.knownContentPackPaths[id]?.let { runCatching { Paths.get(it) }.getOrNull() } ?: (if (id == sixAId) sixARoot else null)
            result += DualColumnPackEntry(
                id = id,
                title = LocalizedMetadata.contentPackName(id, pkg?.name ?: id, root, lang),
                subtitle = LocalizedMetadata.contentPackDescription(id, id, root, lang),
                enabled = true, lockedBottom = false, canEnable = true, canReorder = false, badgeStyle = PackIconBadgeStyle.CUSTOM_CONTENT,
            )
        }
        result += DualColumnPackEntry(
            id = baseId,
            title = LocalizedMetadata.contentPackName(baseId, DefaultBaseContentPack.DISPLAY_FALLBACK_NAME, null, lang),
            subtitle = LocalizedMetadata.contentPackDescription(baseId, baseId, null, lang),
            enabled = true, lockedBottom = true, canEnable = false, badgeStyle = PackIconBadgeStyle.BASE_CONTENT,
        )
        for (id in allKnownNonBase) {
            if (id !in enabledSet) {
                val pkg = checkedById[id]
                val root = pkg?.root ?: eff.knownContentPackPaths[id]?.let { runCatching { Paths.get(it) }.getOrNull() } ?: (if (id == sixAId) sixARoot else null)
                result += DualColumnPackEntry(
                    id = id,
                    title = LocalizedMetadata.contentPackName(id, pkg?.name ?: id, root, lang),
                    subtitle = LocalizedMetadata.contentPackDescription(id, id, root, lang),
                    enabled = false, lockedBottom = false, canEnable = true, canReorder = false, badgeStyle = PackIconBadgeStyle.CUSTOM_CONTENT,
                )
            }
        }
        return contentCards(result, checkedById, packState.lastReport)
    }

    private fun selectedIds() = recoverySelection ?: effectiveSettingsStoreProvider().effective.enabledContentPacks
        .filter { it != DefaultBaseContentPack.ID }

    private fun selectedPaths(ids: List<String>): List<Path>? {
        val saved = effectiveSettingsStoreProvider().effective.knownContentPackPaths
        return ids.map { id ->
            val path = packState.packages.firstOrNull { it.id == id }?.root
                ?: saved[id]?.let { runCatching { Paths.get(it).toAbsolutePath().normalize() }.getOrNull() }
                ?: (if (id == "phase-six-a.json") resolveSixAPackRoot() else null)
            if (path == null) {
                pathError = true
                return null
            }
            path
        }
    }

    // Content precedence is dependency-driven. Never write a cosmetic order or trigger an ineffective reload.
    @Suppress("UNUSED_PARAMETER")
    fun moveSettingsContentPack(packId: String, delta: Int) = Unit

    fun rebuildFree(config: SkirmishLaunchConfig, start: (com.rustedwarfare.reforge.client.assets.ContentPackChoice, SkirmishLaunchConfig) -> Unit) {
        pathError = false
        if (recoverySelection != null) return packState.rejectReload("invalid")
        val paths = selectedPaths(selectedIds()) ?: return packState.rejectReload("invalid")
        reload.requestFree(paths, config, currentOriginalDirectory(), {
            val screen = outGameShell.testAndSandboxScreen
            screen.isVisible && screen.currentMode == TestSandboxMode.FREE_SANDBOX &&
                visualState?.canStart != false && freeSandboxLobbyState.buildLaunchConfig() == config
        }, start)
    }

    fun setSettingsContentPackEnabled(packId: String, enabled: Boolean) {
        if (packId == DefaultBaseContentPack.ID) return
        val ids = selectedIds().filter { it != packId }
        val selected = if (enabled) listOf(packId) + ids else ids
        if (recoverySelection != null) {
            if (!canEditPacks() || packState.busy || reload.pending || selected == recoverySelection) return
            val store = effectiveSettingsStoreProvider()
            try {
                check(store.cliOverrides.enabledContentPacks == null)
                store.update { it.copy(enabledContentPacks = selected) }
                recoverySelection = selected
            } catch (_: Exception) {
                packState.rejectReload("saveFailed")
            }
        } else changeStack(selected)
    }

    fun syncPrimaryContentPackFromSettingsStack() = changeStack(selectedIds())

    fun reloadEnabled(launchPack: ((TestScenarioChoice) -> Unit)? = null) {
        if (!canEditPacks() || packState.busy) return
        pathError = false
        val paths = selectedPaths(selectedIds()) ?: return
        if (paths.isEmpty() && recoverySelection != null) changeStack(emptyList())
        else reload.request(paths, launchPack)
    }

    private fun changeStack(ids: List<String>) {
        if (!canEditPacks() || packState.busy || reload.pending) return
        pathError = false
        if (ids.isNotEmpty()) {
            reload.request(selectedPaths(ids) ?: return)
            return
        }
        if (reload.clear()) {
            recoverySelection = null
            stopLoading()
            selectRoot(initialRoot, initialContent)
            publishModOptions()
            onInvalidateAndRefreshHud()
        }
    }

    private fun selectRoot(root: Path, show: Boolean = true) {
        val normalized = root.toAbsolutePath().normalize()
        val display = if (show) normalized.toString() else ""
        setCustomRootText(display)
        if (outGameShell.bridgeControlsInitialized && !testScenes.selected) outGameShell.rootField.text = display
        if (launch.canEdit) launch.configure(launch.configuration.copy(root = normalized))
        onResetContentQualification()
    }

    private fun resolveSixAPackRoot(): Path? = listOf(
        Paths.get("SimulationTest/public/inputs/phase-six-a-sandbox/json/package"),
        Paths.get("test-scenarios/inputs/phase-six-a-sandbox/json/package"),
        Paths.get("../SimulationTest/public/inputs/phase-six-a-sandbox/json/package"),
    ).firstOrNull { Files.isRegularFile(it.resolve("pack.json")) }?.toAbsolutePath()?.normalize()

    companion object {
        private val discoveredSteamOriginalDir: Path? by lazy {
            discoverLocalSteamRustedWarfareDir()
        }

        internal fun discoverLocalSteamRustedWarfareDir(): Path? {
            System.getProperty("reforge.original.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { prop ->
                val p = runCatching { Paths.get(prop).toAbsolutePath().normalize() }.getOrNull()
                if (p != null && Files.isDirectory(p.resolve("assets/maps/skirmish"))) return p
            }
            val candidateRoots = LinkedHashSet<Path>()
            for (envName in listOf("ProgramFiles(x86)", "ProgramFiles")) {
                System.getenv(envName)?.let { base ->
                    runCatching { Paths.get(base, "Steam") }.getOrNull()?.let { candidateRoots.add(it) }
                }
            }
            for (drive in java.io.File.listRoots().orEmpty()) {
                val dPath = runCatching { drive.toPath() }.getOrNull() ?: continue
                for (sub in listOf("SteamLibrary", "Steam", "Program Files/Steam", "Program Files (x86)/Steam", "Games/Steam")) {
                    runCatching { dPath.resolve(sub) }.getOrNull()?.let { candidateRoots.add(it) }
                }
            }
            val libraryDirs = LinkedHashSet<Path>()
            val vdfPathRegex = Regex(""""path"\s+"([^"]+)"""")
            for (steamRoot in candidateRoots) {
                libraryDirs.add(steamRoot)
                val vdf = steamRoot.resolve("steamapps/libraryfolders.vdf")
                if (Files.isRegularFile(vdf)) {
                    val text = runCatching { readUtf8Text(vdf) }.getOrNull().orEmpty()
                    for (m in vdfPathRegex.findAll(text)) {
                        val rawLib = m.groupValues[1].replace("\\\\", "\\")
                        runCatching { Paths.get(rawLib).toAbsolutePath().normalize() }.getOrNull()?.let { libraryDirs.add(it) }
                    }
                }
            }
            for (lib in libraryDirs) {
                val rw = lib.resolve("steamapps/common/Rusted Warfare")
                if (Files.isDirectory(rw.resolve("assets/maps/skirmish"))) {
                    return rw
                }
            }
            return null
        }
    }
}
