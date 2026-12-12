package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.rustedwarfare.reforge.client.assets.PreparedImagePack
import com.rustedwarfare.reforge.client.assets.ResourceId
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException

/** Full resource proof checks, alongside the unchanged image recipe/pixel reconstruction. */
internal object PcOriginalResourceContracts {
    fun verify(pack: PreparedImagePack, profile: PcOriginalResourceProfile) = verify(pack, profile, null)

    fun verify(pack: PreparedImagePack, profile: PcOriginalResourceProfile, inputs: PcFrozenResourceInputs?) =
        verify(pack, profile, inputs, null)

    fun verify(pack: PreparedImagePack, profile: PcOriginalResourceProfile, inputs: PcFrozenResourceInputs?,
        imageQualification: PcOriginalImageContracts.Qualification?) = verify(pack, profile, inputs, imageQualification, null)

    fun verify(pack: PreparedImagePack, profile: PcOriginalResourceProfile, inputs: PcFrozenResourceInputs?,
        imageQualification: PcOriginalImageContracts.Qualification?, reviewed: PcTrustedOutputVersion?) {
        require(reviewed == null || inputs != null && reviewed.basis == PcTrustedOutputIndex.basis(profile))
        val ctx = VerifyContext(pack, pack.manifest.parent, inputs, reviewed)
        try {
            val bytes = ctx.member("resource-extraction.json")
            val proof = JsonReader().parse(bytes.toString(Charsets.UTF_8))
            if (ctx.number(proof, "schemaVersion") != 1 || proof.get("complete")?.isBoolean != true || !proof.getBoolean("complete") ||
                ctx.text(proof, "profileId") != profile.id || ctx.text(proof, "imageProfileId") != profile.images.id) ctx.bad("Unknown or incomplete resource certificate")
            if (pack.metadata.requiresResourceFormat != 2) ctx.bad("Expected the qualified pictures/sounds capability")
            val expectedImages = verifyImagesSection(ctx, pack, profile, proof, inputs, imageQualification)
            val expectedFiles = expectedImages.toMutableSet().apply { add("extraction.json"); add("sounds.json") }
            verifySoundsAndEventsSection(ctx, pack, profile, proof, reviewed, expectedFiles)
            verifyCompleteOutputFiles(ctx, pack, proof, inputs, reviewed, bytes, expectedFiles)
        } catch (failure: CancellationException) { throw failure }
        catch (failure: Exception) { ctx.bad(failure.message ?: failure.javaClass.name) }
    }

    private class VerifyContext(
        private val pack: PreparedImagePack,
        val root: Path,
        private val inputs: PcFrozenResourceInputs?,
        private val reviewed: PcTrustedOutputVersion?,
    ) {
        fun bad(reason: String): Nothing =
            throw IllegalArgumentException("SOURCE_GENERATED_RESOURCE_PACKAGE_INVALID: ${pack.metadata.id} / $root: $reason")

        fun text(row: JsonValue, key: String): String {
            val value = row.get(key) ?: bad("Missing certificate text $key")
            if (!value.isString) bad("Invalid certificate text $key")
            return value.asString()
        }

        fun number(row: JsonValue, key: String): Int {
            val value = row.get(key) ?: bad("Missing certificate integer $key")
            if (!value.isLong || value.asLong() !in 0..Int.MAX_VALUE.toLong()) bad("Invalid certificate integer $key")
            return value.asInt()
        }

        fun rows(row: JsonValue, key: String): List<JsonValue> {
            val value = row.get(key) ?: bad("Missing certificate array $key")
            if (!value.isArray) bad("Invalid certificate array $key")
            return value.toList()
        }

        fun member(name: String, size: Int? = null, hash: String? = null): ByteArray {
            checkVisualCancellation()
            val file = root.resolve(name).normalize()
            if (!file.startsWith(root) || file == root || name.split('/').any { it.isBlank() || it == "." || it == ".." }) bad("Unsafe certificate member $name")
            if (inputs != null) {
                val frozen = inputs.read(file, PcmAudioDecoder.MAX_BYTES)
                if (frozen.isEmpty() || size != null && frozen.size != size || hash != null && inputs.sha256(file) != hash)
                    bad("Certificate member changed or SHA-256 differs: $name")
                return frozen
            }
            var cursor = root
            for (part in root.relativize(file)) {
                cursor = cursor.resolve(part)
                if (Files.isSymbolicLink(cursor) || cursor.toRealPath() != cursor) bad("Linked certificate member $name")
            }
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) bad("Missing certificate member $name")
            fun attributes() = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS).let { Triple(it.size(), it.lastModifiedTime(), it.fileKey()) }
            val before = attributes()
            if (before.first !in 1..PcmAudioDecoder.MAX_BYTES.toLong() || size != null && before.first != size.toLong()) bad("Certificate member size differs: $name")
            val bytes = Files.newInputStream(file).use { it.readNBytes(before.first.toInt() + 1) }
            if (bytes.size.toLong() != before.first || attributes() != before || hash != null && visualHash(bytes) != hash) bad("Certificate member changed or SHA-256 differs: $name")
            return bytes
        }

        fun checkMember(name: String, size: Int, hash: String) {
            if (reviewed != null) {
                val file = root.resolve(name).normalize()
                if (!file.startsWith(root) || file == root || name.split('/').any { it.isBlank() || it == "." || it == ".." }) bad("Unsafe certificate member $name")
                requireNotNull(inputs).requireMember(file, size.toLong(), hash)
            } else member(name, size, hash)
        }
    }

    private fun verifyImagesSection(
        ctx: VerifyContext,
        pack: PreparedImagePack,
        profile: PcOriginalResourceProfile,
        proof: JsonValue,
        inputs: PcFrozenResourceInputs?,
        imageQualification: PcOriginalImageContracts.Qualification?,
    ): Set<String> {
        val imageBytes = ctx.member("extraction.json", hash = ctx.text(proof, "imageExtractionSha256"))
        val imageProof = imageQualification?.certificate(pack, profile.images, inputs,
            inputs?.sha256(ctx.root.resolve("extraction.json")) ?: visualHash(imageBytes))
            ?: JsonReader().parse(imageBytes.toString(Charsets.UTF_8))
        if (ctx.number(imageProof, "schemaVersion") != 1 || imageProof.get("complete")?.isBoolean != true || !imageProof.getBoolean("complete") ||
            ctx.text(imageProof, "profileId") != profile.images.id) ctx.bad("Image qualification differs")
        val jar = imageProof.get("jar") ?: ctx.bad("Missing source identity")
        if (ctx.text(jar, "path") != "game-lib.jar" || ctx.number(jar, "bytes") != profile.images.jarBytes || ctx.text(jar, "sha256") != profile.images.jarSha256) ctx.bad("Image source identity differs")
        val originalImages = ctx.rows(imageProof, "originalImages")
        val byImage = originalImages.associateBy { ctx.text(it, "path") }
        if (originalImages.size != byImage.size || byImage.keys != profile.images.images.map { it.path }.toSet()) ctx.bad("Image source collection differs")
        val expectedImages = linkedSetOf("pack.json", "images.json")
        val addresses = linkedSetOf<ResourceId>()
        for (source in profile.images.images) {
            val row = byImage.getValue(source.path); val file = "original/${source.path}"
            if (ctx.text(row, "file") != file || ctx.number(row, "bytes") != source.bytes || ctx.text(row, "sha256") != source.sha256 || ctx.text(row, "format") != source.format) ctx.bad("Original image identity differs: ${source.path}")
            if (imageQualification == null) ctx.member(file, source.bytes, source.sha256)
            expectedImages += file
            if (source.format != "XCF") {
                val address = "reforge:original/pc/" + source.path.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
                val png = "renderable/${visualHash(source.path.toByteArray(Charsets.UTF_8))}.png"
                val image = pack.images[ResourceId.parse(address)] ?: ctx.bad("Missing raw image $address")
                if (ctx.text(row, "resourceId") != address || ctx.text(row, "renderableFile") != png || image.declaration.file != png ||
                    image.declaration.frameWidth != source.width || image.declaration.frameHeight != source.height || image.declaration.totalFrames != 1) ctx.bad("Raw image declaration differs: $address")
                if (imageQualification == null) PcOriginalImageContracts.verifyRawPixels(source, ctx.member(file, source.bytes, source.sha256), image)
                expectedImages += png; addresses += ResourceId.parse(address)
            }
        }
        val mappedImages = ctx.rows(imageProof, "mappedImages")
        for (row in mappedImages) { expectedImages += ctx.text(row, "file"); addresses += ResourceId.parse(ctx.text(row, "resourceId")) }
        if (profile.images.mappedImages == null && mappedImages.isNotEmpty()) ctx.bad("Unexpected image recipe mapping")
        if (pack.images.keys != addresses) ctx.bad("Image declaration collection differs")
        val imageOutputs = ctx.rows(imageProof, "outputs"); val imageByFile = imageOutputs.associateBy { ctx.text(it, "file") }
        if (imageOutputs.size != imageByFile.size || imageByFile.keys != expectedImages) ctx.bad("Image proof output range differs")
        return expectedImages
    }

    private fun verifySoundsAndEventsSection(
        ctx: VerifyContext,
        pack: PreparedImagePack,
        profile: PcOriginalResourceProfile,
        proof: JsonValue,
        reviewed: PcTrustedOutputVersion?,
        expectedFiles: MutableSet<String>,
    ) {
        val originals = ctx.rows(proof, "originalSounds"); val bySound = originals.associateBy { ctx.text(it, "path") }
        if (originals.size != bySound.size || bySound.keys != profile.sounds.map { it.path }.toSet()) ctx.bad("Sound source collection differs")
        fun address(path: String) = ResourceId.parse("reforge:original/pc/sounds/" + path.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) })
        for (source in profile.sounds) {
            val row = bySound.getValue(source.path); val file = "original/${source.path}"
            val canonical = "sounds/${visualHash(source.path.toByteArray(Charsets.UTF_8))}.wav"
            if (ctx.text(row, "file") != file || ctx.number(row, "bytes") != source.bytes || ctx.text(row, "sha256") != source.sha256 || ctx.text(row, "format") != source.format ||
                ctx.text(row, "resourceId") != address(source.path).value || ctx.text(row, "canonicalFile") != canonical) ctx.bad("Original audio identity differs: ${source.path}")
            val decoded = if (reviewed == null) PcmAudioDecoder.decode(ctx.member(file, source.bytes, source.sha256), source.path)
            else reviewed.sounds.getValue(canonical).let { known ->
                ctx.checkMember(file, source.bytes, source.sha256)
                val canonicalBytes = ctx.member(canonical, known.bytes, known.sha256)
                PcmAudio(known.channels, known.sampleRate, canonicalBytes.copyOfRange(44, canonicalBytes.size)).also {
                    require(it.frames == known.frames && visualHash(it.wavBytes()) == known.sha256)
                }
            }
            val wav = decoded.wavBytes(); val hash = visualHash(wav)
            if (decoded.channels != source.channels || decoded.sampleRate != source.sampleRate || ctx.number(row, "channels") != decoded.channels ||
                ctx.number(row, "sampleRate") != decoded.sampleRate || ctx.number(row, "frames") != decoded.frames || ctx.number(row, "canonicalBytes") != wav.size ||
                ctx.text(row, "canonicalSha256") != hash) ctx.bad("Canonical audio format differs: ${source.path}")
            ctx.checkMember(canonical, wav.size, hash)
            val sound = pack.sounds[address(source.path)] ?: ctx.bad("Missing sound declaration ${source.path}")
            if (sound.sha256 != hash || sound.bytes != wav.size || sound.channels != decoded.channels || sound.sampleRate != decoded.sampleRate || sound.frames != decoded.frames) ctx.bad("Prepared audio differs: ${source.path}")
            expectedFiles += file; expectedFiles += canonical
        }
        if (pack.sounds.keys != profile.sounds.map { address(it.path) }.toSet()) ctx.bad("Sound declaration collection differs")
        if (pack.soundEvents.keys != profile.events.keys.map(ResourceId::parse).toSet()) ctx.bad("Sound event collection differs")
        val mapped = ctx.rows(proof, "mappedSoundEvents"); val mappedByEvent = mapped.associateBy { ctx.text(it, "eventId") }
        if (mapped.size != mappedByEvent.size || mappedByEvent.keys != profile.events.keys) ctx.bad("Sound mapping evidence differs")
        for ((id, path) in profile.events) {
            val event = pack.soundEvents.getValue(ResourceId.parse(id)); val row = mappedByEvent.getValue(id)
            if (event.append || event.candidates.size != 1 || event.candidates.single().sound != address(path) || event.candidates.single().weight != 1 ||
                ctx.text(row, "sourcePath") != path || ctx.text(row, "resourceId") != address(path).value) ctx.bad("Qualified sound mapping differs: $id")
        }
        val unmapped = ctx.rows(proof, "unmappedSounds").map { if (!it.isString) ctx.bad("Invalid unmapped source"); it.asString() }
        if (unmapped.size != unmapped.toSet().size || unmapped.toSet() != profile.sounds.map { it.path }.toSet() - profile.events.values.toSet()) ctx.bad("Unmapped sound evidence differs")
        val music = ctx.rows(proof, "excludedMusic")
        if (music.map { ctx.text(it, "path") }.distinct().size != music.size || music.any { !ctx.text(it, "path").startsWith("assets/music/") || ctx.text(it, "reason") != "music-out-of-scope" }) ctx.bad("Music exclusion evidence differs")
    }

    private fun verifyCompleteOutputFiles(
        ctx: VerifyContext,
        pack: PreparedImagePack,
        proof: JsonValue,
        inputs: PcFrozenResourceInputs?,
        reviewed: PcTrustedOutputVersion?,
        bytes: ByteArray,
        expectedFiles: Set<String>,
    ) {
        val outputs = ctx.rows(proof, "outputs"); val byFile = outputs.associateBy { ctx.text(it, "file") }
        if (outputs.size != byFile.size || byFile.keys != expectedFiles) ctx.bad("Complete resource output collection differs")
        for (row in outputs) ctx.checkMember(ctx.text(row, "file"), ctx.number(row, "bytes"), ctx.text(row, "sha256"))
        val actual = if (reviewed != null) requireNotNull(inputs).filesUnder(ctx.root) else Files.walk(ctx.root).use { files ->
            files.map { file ->
                if (Files.isSymbolicLink(file) || file.toRealPath() != file) ctx.bad("Linked complete package entry $file")
                file
            }.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.map { ctx.root.relativize(it).toString().replace('\\', '/') }.toList().toSet()
        }
        if (actual != expectedFiles + "resource-extraction.json") ctx.bad("Unaccounted complete resource package files")
        ctx.member("resource-extraction.json", bytes.size, visualHash(bytes))
        if (reviewed == null) { pack.verify(); pack.verifySources() }
    }
}
