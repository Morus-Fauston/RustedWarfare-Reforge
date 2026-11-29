package com.rustedwarfare.reforge.android

import com.badlogic.gdx.utils.JsonReader
import com.rustedwarfare.reforge.client.BuiltInResourcePacks
import com.rustedwarfare.reforge.client.BuiltInUiThemeId
import com.rustedwarfare.reforge.client.ContentPackChoice
import com.rustedwarfare.reforge.client.PreparedResourceSound
import com.rustedwarfare.reforge.client.PreparedVisualAssets
import com.rustedwarfare.reforge.client.ResourceId
import com.rustedwarfare.reforge.client.ResourceImageComposer
import com.rustedwarfare.reforge.client.ResourceImageLayer
import com.rustedwarfare.reforge.client.ResourceImagePreparation
import com.rustedwarfare.reforge.client.ResourcePackMetadata
import com.rustedwarfare.reforge.client.ResourceSoundComposer
import com.rustedwarfare.reforge.client.ResourceSoundEvent
import com.rustedwarfare.reforge.client.ResourceSoundManifest
import com.rustedwarfare.reforge.client.UiTheme
import com.rustedwarfare.reforge.client.UiThemeAssetResolver
import com.rustedwarfare.reforge.client.UiThemeComposer
import com.rustedwarfare.reforge.client.UserSettings
import com.rustedwarfare.reforge.client.UserSettingsStore
import com.rustedwarfare.reforge.client.VisualAssetSelection
import com.rustedwarfare.reforge.client.VisualAssetSettings
import com.rustedwarfare.reforge.client.VisualAssetSource
import com.rustedwarfare.reforge.client.VisualUnitImages
import com.rustedwarfare.reforge.client.contentPackVisuals
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Android production [VisualAssetSettings] implementation (`ENG-P018-008`, Phase VIII Spec §7.5).
 *
 * Composes packaged repository-authored `reforge:base` placeholder sprites, bundled `#1..#30` PCM16 WAV
 * sounds, content-pack unit visuals, and user-selected built-in UI themes (`dark / white / bone`),
 * persisting accepted option changes into [UserSettingsStore].
 */
class AndroidVisualAssetSettings(
    private val userSettingsStore: UserSettingsStore,
    private val cacheRoot: Path,
) : VisualAssetSettings {

    override val availableResourcePacks: List<ResourcePackMetadata> = listOf(
        BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER),
    )

    override val initialError: String? = null

    override val initialSelection: VisualAssetSelection
        get() = VisualAssetSelection(
            source = VisualAssetSource.PLACEHOLDER,
        ).let { sel ->
            val opts = userSettingsStore.effective.allEffectivePackOptions()
            var cur = sel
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
            val normalizedSelection = selection.copy(source = VisualAssetSource.PLACEHOLDER)
            val placeholderBase = buildPlaceholderVisuals(normalizedSelection)
            val base = checked?.let { contentPackVisuals(placeholderBase, it) } ?: placeholderBase
            val metadata = BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER)
            val builtinImages = ResourceImagePreparation.baseLayer(placeholderBase, metadata)
            val baseImages = if (checked == null) {
                builtinImages
            } else {
                val contentOnly = contentPackVisuals(
                    PreparedVisualAssets(
                        VisualAssetSelection(),
                        "content-image-base",
                        "content-image-base",
                        emptyMap(),
                        emptyMap(),
                    ),
                    checked,
                )
                val authored = ResourceImagePreparation.baseLayer(contentOnly, metadata)
                val available = builtinImages.images + authored.images
                ResourceImageLayer(
                    metadata,
                    base.resourcePack.resources.mapValues { (id, path) ->
                        requireNotNull(available[id]).also {
                            require(it.path == path) { "RESOURCE_PACK_BINDING_INVALID: $id" }
                        }
                    },
                    base.identity,
                )
            }
            val baseSounds = cachedBaseSounds
            val images = ResourceImageComposer.compose(
                baseImages.withSounds(baseSounds.sounds, baseSounds.events),
                emptyList(),
            )
            val sounds = ResourceSoundComposer.compose(images)
            val chosenTheme = BuiltInUiThemeId.fromCodeOrDefault(
                normalizedSelection.optionsFor(VisualAssetSource.PLACEHOLDER.resourcePackId)[UserSettings.BASE_THEME_OPTION_ID],
                userSettingsStore.effective.themeId,
            )
            val composedTheme = UiThemeComposer.compose(
                overridesHighToLow = emptyList(),
                base = UiTheme.builtIn(chosenTheme),
            )
            return base
                .withConfiguration(normalizedSelection, base.profileId, base.identity)
                .withResourceImages(images)
                .withResourceSounds(sounds)
                .withUiTheme(composedTheme, UiThemeAssetResolver(emptyList()), emptyList())
                .also { it.verifyForPublication() }
        } finally {
            preparationStatus = null
        }
    }

    override fun applyPrepared(prepared: PreparedVisualAssets) {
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

    private fun buildPlaceholderVisuals(selection: VisualAssetSelection): PreparedVisualAssets {
        val extracted = cachedPlaceholder
        val manifest = extracted.manifest
        val units = manifest.get("unitBindings").associate { binding ->
            fun slot(name: String): Path? = binding.getString(name, null)?.let { extracted.filesById.getValue(it) }
            val body = binding.getString("body")
            val frames = manifest.get("files").first { it.getString("id") == body }.getInt("frames")
            binding.name to VisualUnitImages(
                body = requireNotNull(slot("body")),
                back = slot("back"),
                turret = slot("turret"),
                dead = slot("dead"),
                totalFrames = frames,
                leg = slot("leg"),
                foot = slot("foot"),
                rotor = slot("rotor"),
                weaponTurrets = binding.get("weaponTurrets")?.associate { it.name to extracted.filesById.getValue(it.asString()) }.orEmpty(),
                shadow = slot("shadow"),
                shield = slot("shield"),
                leftWing = slot("leftWing"),
                rightWing = slot("rightWing"),
                beam = slot("beam"),
                beamStart = slot("beamStart"),
                beamEnd = slot("beamEnd"),
                afterburnTrail = slot("afterburnTrail"),
                arm1 = slot("arm1"),
                arm2 = slot("arm2"),
                slotOverlay = slot("slotOverlay"),
            )
        }
        val terrain = manifest.get("terrain").associate { it.name to extracted.filesById.getValue(it.asString()) }
        val sharedEffects = com.rustedwarfare.reforge.client.SpecialVisualEffects.extractFromOutputs(extracted.filesById)
        return PreparedVisualAssets(
            selection = selection,
            profileId = manifest.getString("profileId"),
            identity = extracted.manifestSha256,
            units = units,
            terrain = terrain,
            validate = {
                for (file in extracted.filesById.values) {
                    check(Files.isRegularFile(file)) { "Missing extracted placeholder visual: $file" }
                }
            },
            sharedEffects = sharedEffects,
        )
    }

    private data class ExtractedPlaceholders(
        val manifest: com.badlogic.gdx.utils.JsonValue,
        val manifestSha256: String,
        val filesById: Map<String, Path>,
    )

    private data class ExtractedBaseSounds(
        val sounds: Map<ResourceId, PreparedResourceSound>,
        val events: Map<ResourceId, ResourceSoundEvent>,
    )

    companion object {
        private fun readBundledResource(path: String): ByteArray =
            requireNotNull(AndroidVisualAssetSettings::class.java.getResourceAsStream(path)) {
                "Missing bundled client resource: $path"
            }.use { it.readBytes() }

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun writeVerifiedFile(target: Path, bytes: ByteArray, expectedSha256: String) {
            val norm = target.toAbsolutePath().normalize()
            if (Files.isRegularFile(norm) && Files.size(norm) == bytes.size.toLong()) {
                val existingSha = runCatching { sha256Hex(Files.readAllBytes(norm)) }.getOrNull()
                if (existingSha == expectedSha256) return
            }
            Files.createDirectories(norm.parent)
            val tmp = norm.parent.resolve("${norm.fileName}.tmp-${System.nanoTime()}")
            Files.write(tmp, bytes)
            Files.move(tmp, norm, StandardCopyOption.REPLACE_EXISTING)
        }

        private fun purgeStaleTempFiles(root: Path) {
            if (!Files.isDirectory(root)) return
            runCatching {
                Files.walk(root).use { stream ->
                    stream.filter { p ->
                        Files.isRegularFile(p) && p.fileName?.toString()?.contains(".tmp-") == true
                    }.toList().forEach { Files.deleteIfExists(it) }
                }
            }
        }

        private fun extractPlaceholderSprites(destRoot: Path): ExtractedPlaceholders {
            val normRoot = destRoot.toAbsolutePath().normalize()
            Files.createDirectories(normRoot)
            purgeStaleTempFiles(normRoot)
            val manifestBytes = readBundledResource("/visuals/placeholder/manifest.json")
            val manifest = JsonReader().parse(manifestBytes.toString(Charsets.UTF_8))
            require(manifest.getInt("schemaVersion") == 1) { "Unsupported placeholder manifest schema" }
            val filesById = LinkedHashMap<String, Path>()
            for (entry in manifest.get("files")) {
                val id = entry.getString("id")
                val rel = entry.getString("resource")
                val expectedBytes = entry.getInt("bytes")
                val expectedSha = entry.getString("sha256")
                val target = normRoot.resolve(rel).normalize()
                require(target.startsWith(normRoot)) { "Illegal placeholder path: $rel" }
                val raw = readBundledResource("/visuals/placeholder/$rel")
                require(raw.size == expectedBytes && sha256Hex(raw) == expectedSha) {
                    "Bundled placeholder integrity mismatch: $rel"
                }
                writeVerifiedFile(target, raw, expectedSha)
                filesById[id] = target
            }
            return ExtractedPlaceholders(manifest, sha256Hex(manifestBytes), filesById)
        }

        private fun extractBaseSounds(destRoot: Path): ExtractedBaseSounds {
            val normRoot = destRoot.toAbsolutePath().normalize()
            Files.createDirectories(normRoot)
            purgeStaleTempFiles(normRoot)
            val manifestBytes = readBundledResource("/sounds/sounds.json")
            val declarations = ResourceSoundManifest.read(manifestBytes, "bundled/sounds.json")
            val sounds = LinkedHashMap<ResourceId, PreparedResourceSound>()
            for ((soundId, decl) in declarations.sounds) {
                val raw = readBundledResource("/sounds/${decl.file}")
                val wav = parseCanonicalPcm16Wav(raw, decl.file)
                val sha = sha256Hex(raw)
                val target = normRoot.resolve(decl.file).normalize()
                require(target.startsWith(normRoot)) { "Illegal bundled sound path: ${decl.file}" }
                writeVerifiedFile(target, raw, sha)
                sounds[soundId] = PreparedResourceSound(
                    target,
                    wav.channels,
                    wav.sampleRate,
                    wav.frames,
                    raw.size,
                    sha,
                )
            }
            return ExtractedBaseSounds(sounds, declarations.events)
        }

        private data class WavHeaderInfo(val channels: Int, val sampleRate: Int, val frames: Int)

        private fun parseCanonicalPcm16Wav(bytes: ByteArray, source: String): WavHeaderInfo {
            require(bytes.size >= 44) { "WAV too short: $source" }
            fun ascii(off: Int, len: Int) = String(bytes, off, len, Charsets.US_ASCII)
            fun u16(off: Int) = (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
            fun u32(off: Int) = ByteBuffer.wrap(bytes, off, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            require(ascii(0, 4) == "RIFF" && ascii(8, 4) == "WAVE") { "Invalid RIFF/WAVE header: $source" }
            var offset = 12
            var channels = 0
            var sampleRate = 0
            var frames = 0
            var fmtSeen = false
            while (offset + 8 <= bytes.size) {
                val kind = ascii(offset, 4)
                val chunkSize = u32(offset + 4).toInt()
                val start = offset + 8
                require(chunkSize >= 0 && start + chunkSize <= bytes.size) { "Truncated WAV chunk in $source" }
                when (kind) {
                    "fmt " -> {
                        fmtSeen = true
                        require(u16(start) == 1 && u16(start + 14) == 16) { "Expected PCM16 WAV in $source" }
                        channels = u16(start + 2)
                        sampleRate = u32(start + 4).toInt()
                    }
                    "data" -> {
                        require(fmtSeen && channels in 1..2 && sampleRate > 0) { "Missing fmt before data in $source" }
                        frames = chunkSize / (channels * 2)
                        return WavHeaderInfo(channels, sampleRate, frames)
                    }
                }
                offset = start + chunkSize + (chunkSize and 1)
            }
            error("Missing WAV data chunk in $source")
        }
    }
}
