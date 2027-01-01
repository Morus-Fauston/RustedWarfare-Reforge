package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentSet
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.render.*

/**
 * Shared cross-platform bundled placeholder visual & sound pipeline sunk into `Engine/client`
 * (`ENG-P021-005`). Provides O(1) manifest indexing, unified slot-table unit binding extraction,
 * content-pack layer composition, and pluggable storage adapters (PC / Android / in-memory tests).
 */
object BundledVisualPipeline {
    interface ResourceReader {
        fun readBytes(resourcePath: String): ByteArray
    }

    interface ExtractedFileSink {
        fun writeVerified(relativePath: String, bytes: ByteArray, expectedSha256: String): Path
    }

    data class ManifestFileEntry(
        val id: String,
        val resource: String,
        val bytes: Int,
        val width: Int,
        val height: Int,
        val frames: Int,
        val sha256: String,
    )

    data class ParsedPlaceholderManifest(
        val profileId: String,
        val manifestSha256: String,
        val files: List<ManifestFileEntry>,
        val filesById: Map<String, ManifestFileEntry>,
        val rawJson: JsonValue,
    )

    data class ExtractedPlaceholderOutputs(
        val manifest: ParsedPlaceholderManifest,
        val pathsById: Map<String, Path>,
    )

    data class ExtractedBaseSounds(
        val sounds: Map<ResourceId, PreparedResourceSound>,
        val events: Map<ResourceId, ResourceSoundEvent>,
    )

    data class ComposedBaseVisuals(
        val base: PreparedVisualAssets,
        val baseImages: ResourceImageLayer,
        val builtinImages: ResourceImageLayer,
    )

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    /** Parses `placeholder/manifest.json` once and builds an O(1) lookup table by file ID. */
    fun parsePlaceholderManifest(manifestBytes: ByteArray): ParsedPlaceholderManifest {
        val root = JsonReader().parse(manifestBytes.toString(Charsets.UTF_8))
        require(root.getInt("schemaVersion") == 1) { "PREPARE_FAILED: unsupported placeholder manifest schema" }
        val filesNode = root.get("files")
        val entries = ArrayList<ManifestFileEntry>(filesNode.size)
        val byId = LinkedHashMap<String, ManifestFileEntry>(filesNode.size * 2 + 2)
        var cursor = filesNode.child
        while (cursor != null) {
            val id = cursor.getString("id")
            val entry = ManifestFileEntry(
                id = id,
                resource = cursor.getString("resource"),
                bytes = cursor.getInt("bytes"),
                width = cursor.getInt("width"),
                height = cursor.getInt("height"),
                frames = cursor.getInt("frames", 1),
                sha256 = cursor.getString("sha256"),
            )
            require(byId.put(id, entry) == null) { "PREPARE_FAILED: duplicate placeholder file id $id" }
            entries.add(entry)
            cursor = cursor.next
        }
        return ParsedPlaceholderManifest(
            profileId = root.getString("profileId"),
            manifestSha256 = sha256Hex(manifestBytes),
            files = Collections.unmodifiableList(entries),
            filesById = Collections.unmodifiableMap(byId),
            rawJson = root,
        )
    }

    /** Verifies every declared placeholder asset against its byte length and SHA-256 and writes via [sink]. */
    fun extractPlaceholders(
        reader: ResourceReader,
        sink: ExtractedFileSink,
        manifestResourcePath: String = "/visuals/placeholder/manifest.json",
        resourcePrefix: String = "/visuals/placeholder/",
        checkCancellation: () -> Unit = {},
    ): ExtractedPlaceholderOutputs {
        checkCancellation()
        val manifest = parsePlaceholderManifest(reader.readBytes(manifestResourcePath))
        val pathsById = LinkedHashMap<String, Path>(manifest.files.size * 2 + 2)
        for (entry in manifest.files) {
            checkCancellation()
            val raw = reader.readBytes("$resourcePrefix${entry.resource}")
            require(raw.size == entry.bytes && sha256Hex(raw) == entry.sha256) {
                "PREPARE_FAILED: placeholder integrity mismatch: ${entry.resource}"
            }
            pathsById[entry.id] = sink.writeVerified(entry.resource, raw, entry.sha256)
        }
        return ExtractedPlaceholderOutputs(manifest, Collections.unmodifiableMap(pathsById))
    }

    /** Builds [PreparedVisualAssets] from an O(1)-indexed manifest + output map using the unified slot table. */
    fun buildPreparedPlaceholderVisuals(
        selection: VisualAssetSelection,
        manifest: ParsedPlaceholderManifest,
        outputsById: Map<String, Path>,
        identity: String = manifest.manifestSha256,
        validate: () -> Unit = {},
    ): PreparedVisualAssets {
        val units = buildUnitImagesFromBindings(
            unitBindingsNode = manifest.rawJson.get("unitBindings") ?: JsonValue(JsonValue.ValueType.`object`),
            outputsById = outputsById,
            framesByBodyId = { bodyId -> manifest.filesById.getValue(bodyId).frames },
        )
        val terrain = LinkedHashMap<String, Path>()
        var tNode = manifest.rawJson.get("terrain").child
        while (tNode != null) {
            terrain[tNode.name] = outputsById.getValue(tNode.asString())
            tNode = tNode.next
        }
        val sharedEffects = SpecialVisualEffects.extractFromOutputs(outputsById)
        return PreparedVisualAssets(
            selection = selection,
            profileId = manifest.profileId,
            identity = identity,
            units = units,
            terrain = terrain,
            validate = validate,
            sharedEffects = sharedEffects,
        )
    }

    /** Deep-module factory constructing [PreparedVisualAssets] directly from table-driven bindings. */
    fun buildPreparedVisualsFromBindings(
        selection: VisualAssetSelection,
        profileId: String,
        identity: String,
        unitBindingsNode: JsonValue,
        outputsById: Map<String, Path>,
        framesByBodyId: (String) -> Int,
        terrain: Map<String, Path>,
        validate: () -> Unit,
        sharedEffects: Map<String, Path>,
    ): PreparedVisualAssets {
        val units = buildUnitImagesFromBindings(unitBindingsNode, outputsById, framesByBodyId)
        return PreparedVisualAssets(
            selection = selection,
            profileId = profileId,
            identity = identity,
            units = units,
            terrain = terrain,
            validate = validate,
            sharedEffects = sharedEffects,
        )
    }

    /** Table-driven extraction shared by placeholder and PC original visual profiles (zero 21-field duplication). */
    internal fun buildUnitImagesFromBindings(
        unitBindingsNode: JsonValue,
        outputsById: Map<String, Path>,
        framesByBodyId: (String) -> Int,
    ): Map<String, VisualUnitImages> {
        val units = LinkedHashMap<String, VisualUnitImages>(unitBindingsNode.size * 2 + 2)
        var binding = unitBindingsNode.child
        while (binding != null) {
            val slots = LinkedHashMap<UnitImageSlot, Path>(UnitImageSlot.entries.size)
            for (slot in UnitImageSlot.entries) {
                val outputId = binding.getString(slot.manifestKey, null) ?: continue
                slots[slot] = outputsById.getValue(outputId)
            }
            val bodyId = binding.getString("body")
            val frames = framesByBodyId(bodyId)
            val weaponTurrets = binding.get("weaponTurrets")?.let { node ->
                val map = LinkedHashMap<String, Path>(node.size * 2 + 2)
                var w = node.child
                while (w != null) {
                    map[w.name] = outputsById.getValue(w.asString())
                    w = w.next
                }
                map
            }.orEmpty()
            units[binding.name] = VisualUnitImages.fromSlotMap(
                slots = slots,
                totalFrames = frames,
                weaponTurrets = weaponTurrets,
            )
            binding = binding.next
        }
        return units
    }

    private fun defaultSet(): LoadedContentSet = when (val loaded = ContentLoader.loadBuiltInCoreContentSet()) {
        is ContentResult.Success -> loaded.value
        is ContentResult.Failure -> error(loaded.error.describe())
    }

    /** Bundled sprites fill missing placeholder entries. Explicitly selected content still wins. */
    private fun fillBindings(placeholder: PreparedVisualAssets, content: LoadedContentSet): PreparedVisualAssets {
        val missing = content.units.filterKeys { it !in placeholder.units }
        if (missing.isEmpty()) return placeholder
        val images = missing.mapValues { (_, def) -> def.imageBindings().visualImages() }
        val digest = sha256Hex(content.sources.joinToString { it.sha256 }.toByteArray())
        return PreparedVisualAssets(placeholder.selection, placeholder.profileId, "${placeholder.identity}/base:$digest",
            images + placeholder.units, placeholder.terrain, {
                placeholder.verify()
                val stable = content.verifyStable()
                if (stable is ContentResult.Failure) error(stable.error.describe())
            }, placeholder.sharedEffects)
    }

    fun composeBaseLayer(
        placeholderBase: PreparedVisualAssets,
        checkedContent: ContentPackChoice?,
        metadata: ResourcePackMetadata = BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER),
        defaultContent: LoadedContentSet = defaultSet(),
    ): ComposedBaseVisuals {
        val bundled = fillBindings(placeholderBase, defaultContent)
        val base = checkedContent?.let { contentPackVisuals(bundled, it) } ?: bundled
        val builtinImages = ResourceImagePreparation.baseLayer(bundled, metadata)
        val baseImages = if (checkedContent == null) {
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
                checkedContent,
            )
            val authored = ResourceImagePreparation.contentLayer(contentOnly, metadata, checkedContent)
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
        return ComposedBaseVisuals(base = base, baseImages = baseImages, builtinImages = builtinImages)
    }

    /** Extracts and strictly validates canonical PCM16 WAV base sounds via [CanonicalPcm16Wav]. */
    fun extractBaseSounds(
        reader: ResourceReader,
        sink: ExtractedFileSink,
        manifestResourcePath: String = "/sounds/sounds.json",
        resourcePrefix: String = "/sounds/",
        checkCancellation: () -> Unit = {},
    ): ExtractedBaseSounds {
        checkCancellation()
        val manifestBytes = reader.readBytes(manifestResourcePath)
        val declarations = ResourceSoundManifest.read(manifestBytes, "bundled/sounds.json")
        val sounds = LinkedHashMap<ResourceId, PreparedResourceSound>(declarations.sounds.size * 2 + 2)
        for ((soundId, decl) in declarations.sounds) {
            checkCancellation()
            val raw = reader.readBytes("$resourcePrefix${decl.file}")
            val wav = CanonicalPcm16Wav.decode(raw, decl.file, checkCancellation = checkCancellation)
            val sha = sha256Hex(raw)
            val target = sink.writeVerified(decl.file, raw, sha)
            sounds[soundId] = PreparedResourceSound(
                path = target,
                channels = wav.channels,
                sampleRate = wav.sampleRate,
                frames = wav.frames,
                bytes = raw.size,
                sha256 = sha,
            )
        }
        return ExtractedBaseSounds(
            sounds = Collections.unmodifiableMap(sounds),
            events = declarations.events,
        )
    }

    fun classpathReader(ownerClass: Class<*>): ResourceReader = object : ResourceReader {
        override fun readBytes(resourcePath: String): ByteArray =
            requireNotNull(ownerClass.getResourceAsStream(resourcePath)) {
                "PREPARE_FAILED: missing bundled client resource $resourcePath"
            }.use { it.readBytes() }
    }
}
