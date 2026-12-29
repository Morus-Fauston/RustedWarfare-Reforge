package com.rustedwarfare.reforge.client.assets

import com.rustedwarfare.reforge.client.UserSettings
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections

/** Streaming audio source handle for [com.rustedwarfare.reforge.client.audio.PlaybackMusicFactory]. */
internal sealed interface BgmAudioSource {
    /** Classpath resource inside the application bundle (e.g. `sounds/bgm-shell.ogg`). */
    data class Classpath(val resourcePath: String) : BgmAudioSource

    /** Validated real file inside an enabled resource pack directory on local storage. */
    data class LocalFile(val path: Path) : BgmAudioSource
}

internal data class ResolvedBgmTrack(
    val id: ResourceId,
    val source: BgmAudioSource,
    val gain: Float = 1.0f,
    val loopStartSec: Double = 0.0,
    val providerPackId: String,
    val stems: Map<String, String> = emptyMap(),
    val title: String? = null,
    val artist: String? = null,
)

/**
 * Composes built-in `sounds/bgm.json` and enabled external resource pack `sounds/bgm.json` layers
 * in high-to-low priority order:
 * - Non-empty higher-priority slots override lower-priority slots;
 * - Empty slots `[]` in higher packs fall through cleanly to lower packs (zero accidental silencing);
 * - `match` slots declaring `append: true` merge unique tracks into a multi-track rotation pool.
 */
internal object ResourceBgmComposer {
    data class Layer(
        val packId: String,
        val manifest: ResourceBgmManifest,
        val resolveSource: (relativeOggPath: String) -> BgmAudioSource?,
    )

    class Resolved internal constructor(
        packOrder: List<String>,
        slots: Map<BgmSlot, List<ResolvedBgmTrack>>,
    ) {
        val packOrder: List<String> = Collections.unmodifiableList(ArrayList(packOrder))
        val slots: Map<BgmSlot, List<ResolvedBgmTrack>> = Collections.unmodifiableMap(
            BgmSlot.entries.associateWith { slot ->
                Collections.unmodifiableList(ArrayList(slots[slot].orEmpty()))
            },
        )

        fun tracksFor(slot: BgmSlot): List<ResolvedBgmTrack> = slots[slot].orEmpty()

        val isEmpty: Boolean
            get() = slots.values.all { it.isEmpty() }

        override fun equals(other: Any?): Boolean =
            other is Resolved && packOrder == other.packOrder && slots == other.slots

        override fun hashCode(): Int = 31 * packOrder.hashCode() + slots.hashCode()
    }

    fun withContent(base: Resolved, content: com.rustedwarfare.reforge.core.content.LoadedContentSet?): Resolved {
        if (content == null) return base
        val providers = content.packages.filter { !it.modInfo?.tracks.isNullOrEmpty() }
        if (providers.isEmpty()) return base
        val used = content.provenance.values.mapTo(hashSetOf()) { it.packageId }
        val exclusive = providers.filter { it.id in used && it.modInfo?.exclusiveMusic == true }
        val tracks = if (exclusive.isEmpty()) base.tracksFor(BgmSlot.MATCH).toMutableList() else mutableListOf()
        for (pack in exclusive.ifEmpty { providers.filter { it.modInfo?.addToNormalPlaylist == true } }) {
            requireNotNull(pack.modInfo).tracks.forEachIndexed { index, path ->
                tracks += ResolvedBgmTrack(ResourceId.parse("${pack.id}/music/$index"),
                    BgmAudioSource.LocalFile(path), providerPackId = pack.id)
            }
        }
        return Resolved(base.packOrder + providers.map { it.id }, base.slots + (BgmSlot.MATCH to tracks))
    }

    val EMPTY: Resolved = Resolved(emptyList(), emptyMap())

    /**
     * Composes [layersHighToLow] (highest priority at index 0, built-in base last).
     * Duplicate pack IDs are rejected deterministically.
     */
    fun compose(layersHighToLow: List<Layer>): Resolved {
        val order = layersHighToLow.map { it.packId }
        require(order.distinct().size == order.size) {
            "RESOURCE_PACK_BGM_COMBINATION_INVALID: Duplicate pack ID in BGM stack: $order"
        }
        val merged = BgmSlot.entries.associateWith { ArrayList<ResolvedBgmTrack>() }

        // Apply low-to-high so higher-priority packs override or append cleanly on top of lower packs.
        for (layer in layersHighToLow.asReversed()) {
            for (slot in BgmSlot.entries) {
                val decl = layer.manifest.declarationFor(slot) ?: continue
                if (decl.tracks.isEmpty()) continue
                val resolvedTracks = ArrayList<ResolvedBgmTrack>(decl.tracks.size)
                for (t in decl.tracks) {
                    val src = layer.resolveSource(t.file) ?: continue
                    resolvedTracks.add(
                        ResolvedBgmTrack(
                            id = t.id,
                            source = src,
                            gain = t.gain,
                            loopStartSec = t.loopStartSec,
                            providerPackId = layer.packId,
                            stems = t.stems,
                            title = t.title,
                            artist = t.artist,
                        ),
                    )
                }
                if (resolvedTracks.isEmpty()) continue

                val target = merged.getValue(slot)
                if (slot == BgmSlot.MATCH && decl.append && target.isNotEmpty()) {
                    // Merge while keeping deterministic order: higher-priority tracks replace same-ID lower tracks.
                    val byId = LinkedHashMap<ResourceId, ResolvedBgmTrack>(target.size + resolvedTracks.size)
                    for (existing in target) byId[existing.id] = existing
                    for (incoming in resolvedTracks) byId[incoming.id] = incoming
                    target.clear()
                    target.addAll(byId.values)
                } else {
                    target.clear()
                    target.addAll(resolvedTracks)
                }
            }
        }
        return Resolved(order, merged)
    }

    /**
     * Loads and composes the effective BGM catalog from the built-in `sounds/bgm.json` classpath
     * resource and all enabled external resource pack directories in [enabledPackIdsHighToLow].
     * Missing or unreadable external pack BGM files degrade silently without crashing or log spam.
     */
    fun loadFromEnabledPacks(
        enabledPackIdsHighToLow: List<String>,
        packManifestPaths: Map<String, Path>,
        builtInManifestResource: String = "sounds/bgm.json",
        builtInSoundPrefix: String = "sounds/",
        classLoader: ClassLoader = ResourceBgmComposer::class.java.classLoader,
    ): Resolved {
        val layers = ArrayList<Layer>(enabledPackIdsHighToLow.size + 1)
        val seen = HashSet<String>()

        for (rawId in enabledPackIdsHighToLow) {
            val packId = rawId.trim()
            if (packId.isEmpty() || !seen.add(packId)) continue
            if (packId == UserSettings.BASE_RESOURCE_PACK_ID) continue
            val manifestPath = packManifestPaths[packId] ?: continue
            loadPackDirectoryLayer(packId, manifestPath)?.let(layers::add)
        }

        // Built-in `reforge:base` always sits at the bottom of the priority stack.
        loadBuiltInClasspathLayer(
            packId = UserSettings.BASE_RESOURCE_PACK_ID,
            manifestResource = builtInManifestResource,
            soundPrefix = builtInSoundPrefix,
            classLoader = classLoader,
        )?.let(layers::add)

        return compose(layers)
    }

    /** Convenience overload accepting string manifest paths from [UserSettings.knownResourcePackPaths]. */
    fun loadFromSettings(
        settings: UserSettings,
        extraPackManifestPaths: Map<String, Path> = emptyMap(),
        classLoader: ClassLoader = ResourceBgmComposer::class.java.classLoader,
    ): Resolved {
        val paths = LinkedHashMap<String, Path>(settings.knownResourcePackPaths.size + extraPackManifestPaths.size)
        for ((id, raw) in settings.knownResourcePackPaths) {
            runCatching { Paths.get(raw) }.getOrNull()?.let { paths[id] = it }
        }
        paths.putAll(extraPackManifestPaths)
        return loadFromEnabledPacks(
            enabledPackIdsHighToLow = settings.enabledResourcePacks,
            packManifestPaths = paths,
            classLoader = classLoader,
        )
    }

    internal fun loadBuiltInClasspathLayer(
        packId: String = UserSettings.BASE_RESOURCE_PACK_ID,
        manifestResource: String = "sounds/bgm.json",
        soundPrefix: String = "sounds/",
        classLoader: ClassLoader = ResourceBgmComposer::class.java.classLoader,
    ): Layer? {
        val cleanManifest = manifestResource.removePrefix("/")
        val cleanPrefix = soundPrefix.removePrefix("/").let { if (it.isEmpty() || it.endsWith("/")) it else "$it/" }
        val bytes = classLoader.getResourceAsStream(cleanManifest)?.use { it.readBytes() } ?: return null
        val manifest = runCatching { ResourceBgmManifest.read(bytes, "classpath:$cleanManifest") }.getOrNull() ?: return null
        return Layer(
            packId = packId,
            manifest = manifest,
            resolveSource = { rel ->
                val full = "$cleanPrefix$rel"
                if (classLoader.getResource(full) != null) BgmAudioSource.Classpath(full) else null
            },
        )
    }

    internal fun loadPackDirectoryLayer(packId: String, manifestOrRoot: Path): Layer? {
        val root = runCatching {
            val abs = manifestOrRoot.toAbsolutePath().normalize()
            val dir = if (Files.isDirectory(abs, NOFOLLOW_LINKS)) abs else abs.parent
            dir?.takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) }?.toRealPath()
        }.getOrNull() ?: return null

        val soundsDir = root.resolve("sounds")
        val candidates = listOf(
            soundsDir.resolve("bgm.json") to soundsDir,
            soundsDir.resolve("bgm.hjson") to soundsDir,
            root.resolve("bgm.json") to root,
            root.resolve("bgm.hjson") to root,
        )
        val found = candidates.firstOrNull { (file, _) -> Files.isRegularFile(file, NOFOLLOW_LINKS) } ?: return null
        val (bgmFile, baseDir) = found
        val realBgm = runCatching { bgmFile.toRealPath() }.getOrNull() ?: return null
        if (!realBgm.startsWith(root)) return null
        val size = runCatching { Files.size(realBgm) }.getOrDefault(-1L)
        if (size <= 0L || size > ResourceBgmManifest.MAX_MANIFEST_BYTES) return null

        val manifest = runCatching {
            ResourceBgmManifest.read(Files.readAllBytes(realBgm), realBgm.fileName.toString())
        }.getOrNull() ?: return null

        return Layer(
            packId = packId,
            manifest = manifest,
            resolveSource = { rel -> resolveSafeOggFile(root, baseDir, rel) },
        )
    }

    private fun resolveSafeOggFile(packRootReal: Path, manifestBaseDir: Path, relativeOgg: String): BgmAudioSource.LocalFile? {
        val candidate = listOf(
            manifestBaseDir.resolve(relativeOgg).normalize(),
            packRootReal.resolve(relativeOgg).normalize(),
        ).firstOrNull { Files.isRegularFile(it, NOFOLLOW_LINKS) } ?: return null
        val real = runCatching { candidate.toRealPath() }.getOrNull() ?: return null
        if (!real.startsWith(packRootReal)) return null
        if (!real.fileName.toString().endsWith(".ogg", ignoreCase = true)) return null
        return BgmAudioSource.LocalFile(real)
    }
}
