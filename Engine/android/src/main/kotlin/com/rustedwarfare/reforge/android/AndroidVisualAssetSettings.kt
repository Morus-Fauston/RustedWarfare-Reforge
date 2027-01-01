package com.rustedwarfare.reforge.android

import com.rustedwarfare.reforge.client.assets.BuiltInResourcePacks
import com.rustedwarfare.reforge.client.BuiltInUiThemeId
import com.rustedwarfare.reforge.client.assets.BundledVisualPipeline
import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.assets.PreparedVisualAssets
import com.rustedwarfare.reforge.client.assets.ResourceImageLayer
import com.rustedwarfare.reforge.client.assets.ResourcePackSelectionCodec
import com.rustedwarfare.reforge.client.assets.PreparedImagePack
import com.rustedwarfare.reforge.client.assets.ResourceImageComposer
import com.rustedwarfare.reforge.client.assets.ResourceImagePreparation
import com.rustedwarfare.reforge.client.assets.ResourcePackMetadata
import com.rustedwarfare.reforge.client.assets.ResourceSoundComposer
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.assets.UiThemeAssetResolver
import com.rustedwarfare.reforge.client.assets.UiThemeComposer
import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.assets.VisualAssetSelection
import com.rustedwarfare.reforge.client.assets.VisualAssetSettings
import com.rustedwarfare.reforge.client.assets.VisualAssetSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Android production [VisualAssetSettings] thin storage adapter (`ENG-P018-008`, refactored in `ENG-P021-005`).
 *
 * Delegates O(1) manifest indexing, slot-table unit binding, content-pack base layer composition,
 * and strict PCM16 WAV validation to shared `Engine/client` [BundledVisualPipeline].
 */
class AndroidVisualAssetSettings(
    private val userSettingsStore: UserSettingsStore,
    private val cacheRoot: Path,
    private val bundledOriginalVisualsRoot: Path? = null,
    private val defaultPackRoot: Path? = null,
    override val originalGameAssetsEnabled: Boolean = true,
) : VisualAssetSettings {

    // Android stages its default pack as ordinary files. APK resources do not expose a JVM ZIP filesystem.
    private val installedDefault by lazy {
        defaultPackRoot?.takeIf { Files.isRegularFile(it.resolve("pack.json")) }?.let { root ->
            when (val result = com.rustedwarfare.reforge.core.content.ContentLoader.loadContentPacks(listOf(root))) {
                is com.rustedwarfare.reforge.core.content.ContentResult.Success -> result.value
                is com.rustedwarfare.reforge.core.content.ContentResult.Failure -> error(result.error.describe())
            }
        }
    }


    private val hasBundledOriginal: Boolean
        get() = originalGameAssetsEnabled && bundledOriginalVisualsRoot != null &&
            Files.isRegularFile(bundledOriginalVisualsRoot.resolve("manifest.json"))

    override val availableResourcePacks: List<ResourcePackMetadata> =
        if (hasBundledOriginal) {
            BuiltInResourcePacks.all
        } else {
            listOf(BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER))
        }

    private val catalog = userSettingsStore.file.resolveSibling("resource-catalog.json")
    @Volatile private var saved = runCatching {
        if (Files.isRegularFile(catalog)) {
            val lines = Files.readAllLines(catalog)
            ResourcePackSelectionCodec.read(lines[0], lines[1])
        } else null
    }
    override val initialError: String? = saved.exceptionOrNull()?.message

    override fun checkImagePack(path: Path) = PreparedImagePack.readManaged(
        if (Files.isDirectory(path)) listOf("pack.json", "pack.hjson").map(path::resolve).single { Files.isRegularFile(it) }
        else path,
    )

    override val initialSelection: VisualAssetSelection
        get() = VisualAssetSelection(
            source = if (hasBundledOriginal) VisualAssetSource.ORIGINAL else VisualAssetSource.PLACEHOLDER,
            originalDirectory = bundledOriginalVisualsRoot?.takeIf { hasBundledOriginal },
        ).let { sel ->
            val opts = userSettingsStore.effective.allEffectivePackOptions()
            val stack = saved.getOrNull()
            var cur = if (stack == null) sel else sel.copy(packs = stack)
            for ((packId, map) in opts) {
                for ((optId, optVal) in map) {
                    cur = cur.withPackOption(packId, optId, optVal)
                }
            }
            cur
        }

    @Volatile
    override var preparationStatus: String? = null
        private set

    private val cachedPlaceholder by lazy { extractPlaceholderSprites(cacheRoot.resolve("placeholder-v2")) }
    private val cachedBaseSounds by lazy { extractBaseSounds(cacheRoot.resolve("sounds-v2")) }

    override fun prepare(selection: VisualAssetSelection): PreparedVisualAssets =
        prepareForContent(selection, null)

    @Synchronized
    override fun prepareForContent(
        selection: VisualAssetSelection,
        content: ContentPackChoice?,
    ): PreparedVisualAssets {
        preparationStatus = "Preparing built-in visuals and audio..."
        try {
            val checked = content?.revalidate()
            val useOriginal = hasBundledOriginal && selection.usesOriginalAssets
            val normalizedSelection = selection.copy(
                source = if (useOriginal) VisualAssetSource.ORIGINAL else VisualAssetSource.PLACEHOLDER,
                originalDirectory = bundledOriginalVisualsRoot?.takeIf { hasBundledOriginal },
            )
            val placeholderBase = buildPlaceholderVisuals(normalizedSelection.copy(source = VisualAssetSource.PLACEHOLDER))
            val composedBase = installedDefault?.let {
                BundledVisualPipeline.composeBaseLayer(placeholderBase, checked, defaultContent = it)
            } ?: BundledVisualPipeline.composeBaseLayer(placeholderBase, checked)
            val bundledOriginal = if (useOriginal) {
                buildBundledOriginalVisuals(normalizedSelection, requireNotNull(bundledOriginalVisualsRoot))
            } else {
                null
            }
            val originalLayers = if (bundledOriginal != null) {
                listOf(
                    ResourceImagePreparation.baseLayer(
                        bundledOriginal,
                        BuiltInResourcePacks.forSource(VisualAssetSource.ORIGINAL),
                    ),
                )
            } else {
                emptyList()
            }
            val baseSounds = cachedBaseSounds
            val users = normalizedSelection.packs.enabledUserPacks.map { id ->
                val expected = normalizedSelection.packs.catalog.single { it.id == id }
                val pack = checkImagePack(expected.manifest)
                require(pack.catalogEntry == expected)
                pack to pack.resolveActiveVariant(normalizedSelection.optionsFor(id))
            }
            val userLayers = users.map { (pack, variant) ->
                ResourceImageLayer(pack.metadata, variant.images, pack.identity, pack.sources, pack::verifySources)
                    .withSounds(variant.sounds, variant.soundEvents)
            }
            val patches = users.flatMap { it.second.uiThemePatchesLowToHigh.asReversed() }
            val images = ResourceImageComposer.compose(
                composedBase.baseImages.withSounds(baseSounds.sounds, baseSounds.events),
                (userLayers + originalLayers).sortedBy { normalizedSelection.packs.enabled.indexOf(it.metadata.id.value) },
            )
            val sounds = ResourceSoundComposer.compose(images)
            val chosenTheme = BuiltInUiThemeId.fromCodeOrDefault(
                normalizedSelection.optionsFor(VisualAssetSource.PLACEHOLDER.resourcePackId)[UserSettings.BASE_THEME_OPTION_ID],
                userSettingsStore.effective.themeId,
            )
            val composedTheme = UiThemeComposer.compose(
                overridesHighToLow = patches,
                base = UiTheme.builtIn(chosenTheme),
            )
            return composedBase.base
                .withConfiguration(
                    normalizedSelection,
                    bundledOriginal?.profileId ?: composedBase.base.profileId,
                    bundledOriginal?.identity ?: composedBase.base.identity,
                )
                .withResourceImages(images)
                .withResourceSounds(sounds)
                .withUiTheme(composedTheme, UiThemeAssetResolver(users.map { it.first.manifest.parent }), patches)
                .also { it.verifyForPublication() }
        } finally {
            preparationStatus = null
        }
    }

    override fun applyPrepared(prepared: PreparedVisualAssets) {
        val packs = prepared.selection.packs
        Files.createDirectories(catalog.parent)
        val temp = Files.createTempFile(catalog.parent, ".catalog-", ".tmp")
        try {
            Files.write(temp, listOf(ResourcePackSelectionCodec.catalog(packs), ResourcePackSelectionCodec.enabled(packs)))
            Files.move(temp, catalog, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            saved = Result.success(packs)
        } finally {
            Files.deleteIfExists(temp)
        }
        val chosenThemeCode = prepared.selection
            .optionsFor(VisualAssetSource.PLACEHOLDER.resourcePackId)[UserSettings.BASE_THEME_OPTION_ID]
        if (!chosenThemeCode.isNullOrBlank()) {
            userSettingsStore.update { current ->
                current.withPackOption(
                    UserSettings.BASE_RESOURCE_PACK_ID,
                    UserSettings.BASE_THEME_OPTION_ID,
                    chosenThemeCode,
                )
            }
        }
    }

    override fun loadSavedSelection(): VisualAssetSelection = initialSelection

    private fun buildBundledOriginalVisuals(selection: VisualAssetSelection, root: Path): PreparedVisualAssets {
        val normRoot = root.toAbsolutePath().normalize()
        val manifestBytes = Files.readAllBytes(normRoot.resolve("manifest.json"))
        val manifest = BundledVisualPipeline.parsePlaceholderManifest(manifestBytes)
        val outputsById = LinkedHashMap<String, Path>(manifest.files.size * 2 + 2)
        for (entry in manifest.files) {
            val path = normRoot.resolve(entry.resource).normalize()
            require(path.startsWith(normRoot) && Files.isRegularFile(path)) {
                "Missing bundled original visual file: ${entry.resource}"
            }
            outputsById[entry.id] = path
        }
        return BundledVisualPipeline.buildPreparedPlaceholderVisuals(
            selection = selection,
            manifest = manifest,
            outputsById = outputsById,
            identity = manifest.manifestSha256,
            validate = {
                for (file in outputsById.values) {
                    check(Files.isRegularFile(file)) { "Missing bundled original visual: $file" }
                }
            },
        )
    }

    private fun buildPlaceholderVisuals(selection: VisualAssetSelection): PreparedVisualAssets {
        val extracted = cachedPlaceholder
        return BundledVisualPipeline.buildPreparedPlaceholderVisuals(
            selection = selection,
            manifest = extracted.manifest,
            outputsById = extracted.pathsById,
            identity = extracted.manifest.manifestSha256,
            validate = {
                for (file in extracted.pathsById.values) {
                    check(Files.isRegularFile(file)) { "Missing extracted placeholder visual: $file" }
                }
            },
        )
    }

    companion object {
        private val reader = BundledVisualPipeline.classpathReader(AndroidVisualAssetSettings::class.java)

        private fun writeVerifiedFile(destRoot: Path, relativePath: String, bytes: ByteArray, expectedSha256: String): Path {
            val target = destRoot.resolve(relativePath).normalize()
            require(target.startsWith(destRoot)) { "Illegal bundled path: $relativePath" }
            val norm = target.toAbsolutePath().normalize()
            if (Files.isRegularFile(norm) && Files.size(norm) == bytes.size.toLong()) {
                val existingSha = runCatching { BundledVisualPipeline.sha256Hex(Files.readAllBytes(norm)) }.getOrNull()
                if (existingSha == expectedSha256) return norm
            }
            Files.createDirectories(norm.parent)
            val tmp = norm.parent.resolve("${norm.fileName}.tmp-${System.nanoTime()}")
            Files.write(tmp, bytes)
            Files.move(tmp, norm, StandardCopyOption.REPLACE_EXISTING)
            return norm
        }

        private fun purgeStaleTempFiles(root: Path) {
            if (!Files.isDirectory(root)) return
            runCatching {
                Files.walk(root).use { stream ->
                    val stale = stream.filter { p ->
                        Files.isRegularFile(p) && p.fileName?.toString()?.contains(".tmp-") == true
                    }.collect(java.util.stream.Collectors.toList())
                    stale.forEach { Files.deleteIfExists(it) }
                }
            }
        }

        private fun diskSink(destRoot: Path): BundledVisualPipeline.ExtractedFileSink {
            val normRoot = destRoot.toAbsolutePath().normalize()
            Files.createDirectories(normRoot)
            purgeStaleTempFiles(normRoot)
            return object : BundledVisualPipeline.ExtractedFileSink {
                override fun writeVerified(relativePath: String, bytes: ByteArray, expectedSha256: String): Path =
                    writeVerifiedFile(normRoot, relativePath, bytes, expectedSha256)
            }
        }

        private fun extractPlaceholderSprites(destRoot: Path): BundledVisualPipeline.ExtractedPlaceholderOutputs =
            BundledVisualPipeline.extractPlaceholders(reader, diskSink(destRoot))

        private fun extractBaseSounds(destRoot: Path): BundledVisualPipeline.ExtractedBaseSounds =
            BundledVisualPipeline.extractBaseSounds(reader, diskSink(destRoot))
    }
}
