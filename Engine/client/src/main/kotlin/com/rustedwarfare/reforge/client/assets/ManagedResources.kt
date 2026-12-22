package com.rustedwarfare.reforge.client.assets

import com.rustedwarfare.reforge.client.audio.CanonicalPcm16Wav
import com.rustedwarfare.reforge.core.content.ContentSourceIdentity
import com.rustedwarfare.reforge.core.content.PngImages
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Managed mobile packs are immutable generations. No platform image decoder or GL object is needed here. */
internal fun readManagedResources(manifest: Path): PreparedImagePack {
    val root = manifest.parent
    require(root.toRealPath() == root && manifest.fileName.toString() in setOf("pack.json", "pack.hjson"))
    val inputs = linkedMapOf<Path, ContentSourceIdentity>()
    fun bytes(file: Path, limit: Int = 16 * 1024 * 1024): ByteArray {
        check(!Thread.currentThread().isInterrupted)
        require(file.normalize() == file && file.startsWith(root) && file.toRealPath() == file)
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) in 1..limit)
        val data = Files.readAllBytes(file)
        val source = ContentSourceIdentity(file, data.size.toLong(), BundledVisualPipeline.sha256Hex(data))
        val previous = inputs.put(file, source)
        require(previous == null || previous == source)
        return data
    }
    fun verify() {
        for (source in inputs.values) bytes(source.path)
    }
    fun declared(base: String): Path? {
        val candidates = listOf("json", "hjson").map { root.resolve("$base.$it") }.filter { Files.exists(it, NOFOLLOW_LINKS) }
        require(candidates.size <= 1)
        return candidates.singleOrNull()
    }
    fun media(list: Path, path: String): Path {
        val local = list.parent.resolve(path).normalize()
        require(local.startsWith(root))
        return if (Files.exists(local, NOFOLLOW_LINKS)) local else root.resolve(path).normalize()
    }
    val metadata = ResourcePackMetadata.read(bytes(manifest), manifest.toString())
    fun images(list: Path): Map<ResourceId, PreparedResourceImage> =
        ResourceImageManifest.read(bytes(list), list.toString()).images.mapValues { (_, declaration) ->
            val file = media(list, declaration.file)
            val size = PngImages.inspect(bytes(file))
            require(size.width % declaration.totalFrames == 0 &&
                (size.width / declaration.totalFrames).toLong() * declaration.frameHeight == size.height.toLong() * declaration.frameWidth)
            PreparedResourceImage(file, declaration, size.width, size.height)
        }

    fun sounds(list: Path?): Pair<Map<ResourceId, PreparedResourceSound>, Map<ResourceId, ResourceSoundEvent>> {
        if (list == null) return emptyMap<ResourceId, PreparedResourceSound>() to emptyMap()
        val declarations = ResourceSoundManifest.read(bytes(list), list.toString())
        require(metadata.requiresResourceFormat >= maxOf(2, declarations.requiredResourceFormat))
        val clips = declarations.sounds.mapValues { (_, declaration) ->
            val file = media(list, declaration.file)
            val data = bytes(file)
            val pcm = CanonicalPcm16Wav.decode(data, file.toString())
            require(file.toString().endsWith(".wav", true) && data.contentEquals(pcm.wavBytes()))
            PreparedResourceSound(file, pcm.channels, pcm.sampleRate, pcm.frames, data.size, inputs.getValue(file).sha256)
        }
        return clips to declarations.events
    }

    fun theme(path: String): Pair<UiThemePatch, ByteArray> {
        val file = requireNotNull(UiThemeComposer.resolveStrictPackFile(root, path))
        val data = bytes(file, UiThemeComposer.MAX_THEME_BYTES)
        val patch = UiThemePatch.read(data, file.toString(), requireFull = false)
        for (name in patch.assets.values.filterNotNull()) bytes(requireNotNull(UiThemeComposer.resolveStrictPackFile(root, name)))
        return patch to data
    }

    val base = images(requireNotNull(declared("images")))
    val (clips, events) = sounds(declared("sounds"))
    val skin = UiThemeComposer.PACK_THEME_FILE.takeIf { Files.exists(root.resolve(it), NOFOLLOW_LINKS) }?.let(::theme)
    val variants = linkedMapOf<PackVariantKey, PackVariantKey.PreparedOverlay>()
    for (option in metadata.options) {
        for ((value, spec) in option.nonEmptyOverlays()) {
            val patch = spec.uiTheme?.let(::theme)
            val (sounds, soundEvents) = sounds(spec.sounds?.let(root::resolve))
            variants[PackVariantKey(option.id, value)] = PackVariantKey.PreparedOverlay(
                patch?.first, patch?.second, spec.uiTheme, spec.images?.let { images(root.resolve(it)) }.orEmpty(), sounds, soundEvents,
            )
        }
    }
    val hashes = inputs.entries.sortedBy { it.key.toString() }.joinToString("\n") { (path, source) ->
        root.relativize(path).toString() + ":" + source.sha256
    }
    return PreparedImagePack(
        metadata, manifest, BundledVisualPipeline.sha256Hex(hashes.toByteArray()), base, inputs.values.toList(),
        ::verify, ::verify, clips, events, baseUiThemePatch = skin?.first, baseUiThemeRawBytes = skin?.second, variants = variants,
    )
}
