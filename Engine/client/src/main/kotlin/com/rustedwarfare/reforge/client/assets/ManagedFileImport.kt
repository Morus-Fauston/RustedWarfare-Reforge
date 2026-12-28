package com.rustedwarfare.reforge.client.assets
import com.rustedwarfare.reforge.client.BootstrapScreen.ExternalDocument

import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.replay.ReplayArchive
import com.rustedwarfare.reforge.core.content.*
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.UUID

internal enum class ManagedKind(val folder: String) {
    CONTENT("mods"), RESOURCE("resourcepacks"), MAP("maps"), REPLAY("replays"),
}

internal data class ManagedFile(
    val kind: ManagedKind,
    val file: Path,
    val id: String? = null,
    val resource: PreparedImagePack? = null,
    val map: MapDefinition? = null,
)

internal fun managedFiles(root: Path, vararg suffixes: String): List<Path> {
    if (suffixes.isEmpty() || !Files.isDirectory(root, NOFOLLOW_LINKS) || root.toRealPath() != root) return emptyList()
    return Files.newDirectoryStream(root, "import-*").use { entries ->
        entries.filter { Files.isDirectory(it, NOFOLLOW_LINKS) && it.toRealPath() == it }.mapNotNull { dir ->
            Files.newDirectoryStream(dir).use { files ->
                files.singleOrNull { candidate ->
                    val name = candidate.fileName.toString()
                    val matched = suffixes.any { s -> name.endsWith(s, ignoreCase = true) }
                    if (!matched) {
                        false
                    } else if (Files.isRegularFile(candidate, NOFOLLOW_LINKS)) {
                        true
                    } else {
                        name.endsWith(".map", ignoreCase = true) &&
                            Files.isDirectory(candidate, NOFOLLOW_LINKS) &&
                            Files.isRegularFile(candidate.resolve("map.json"), NOFOLLOW_LINKS)
                    }
                }
            }
        }.sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
    }
}

/** The file worker and directory scanner publish only the rejected filename, never a host path. */
internal object MissionMapNotice {
    @Volatile var rejectedImport: String? = null
    @Volatile var rejectedEntry: String? = null

    fun waveError(error: ContentError): Boolean =
        error.code == ContentErrorCode.UNSUPPORTED_FEATURE && error.field == "survivalWaves"

    fun current(): String? = (rejectedImport ?: rejectedEntry)?.let { UiStrings.get("mission.defaultWaves") + " · " + it }
}

internal class ImportCancelled : Exception()

internal class DuplicatePack : IllegalArgumentException()

internal class ManagedFileImport(
    private val library: Path,
    private val original: Path?,
    private val checkResource: (Path) -> PreparedImagePack,
    private val contentIds: Set<String> = emptySet(),
    private val resourceIds: Set<String> = emptySet(),
    private val inspectResource: (Path) -> PreparedImagePack = checkResource,
    private val mapIds: Set<String> = emptySet(),
    private val confirmHazards: (List<com.rustedwarfare.reforge.core.sim.script.ScriptHazard>) -> Boolean = { false },
) {
    fun receive(source: ExternalDocument): ManagedFile {
        ManagedArchive.checkName(source.name)
        val root = Files.createDirectories(library).toRealPath()
        val work = Files.createTempDirectory(root, ".incoming-")
        try {
            val payload = Files.createDirectory(work.resolve("payload"))
            val lowerName = source.name.lowercase()
            if (lowerName.endsWith(ReplayArchive.CAM_SIDECAR_SUFFIX)) {
                val stem = source.name.dropLast(ReplayArchive.CAM_SIDECAR_SUFFIX.length)
                val tempCam = payload.resolve("incoming.cam.json")
                copy(source.open(), tempCam, 4)
                val rawCamJson = String(Files.readAllBytes(tempCam), Charsets.UTF_8)
                val parsed = com.rustedwarfare.reforge.client.replay.ReplayDirectorTrack.decodeJson(rawCamJson)
                require(!parsed.isEmpty) { "Sidecar .cam.json contains no keyframes" }
                val replaysDir = root.resolve(ManagedKind.REPLAY.folder)
                val archive = ReplayArchive(root.resolve("diagnostics"))
                val stemMatches = archive.allReplayFiles().filter { candidate ->
                    ReplayArchive.stripReplaySuffix(candidate.fileName.toString()).equals(stem, ignoreCase = true)
                }
                require(stemMatches.isNotEmpty()) { "No matching replay found for sidecar '${source.name}'" }
                val compatible = stemMatches.filter { candidate ->
                    runCatching { parsed.validateAgainstReplay(candidate) }.isSuccess
                }
                val matched = when (compatible.size) {
                    0 -> throw IllegalArgumentException(
                        "Sidecar '${source.name}' does not match replay identity, lastStep, or sub-worlds",
                    )
                    1 -> compatible.single()
                    else -> throw IllegalArgumentException(
                        "Ambiguous matching replays for sidecar '${source.name}'; disambiguate target replay first",
                    )
                }
                require(matched.toAbsolutePath().normalize().startsWith(replaysDir.toAbsolutePath().normalize()))
                val saved = archive.importCamSidecar(matched, rawCamJson)
                return ManagedFile(ManagedKind.REPLAY, saved)
            }
            val checked = when (source.name.substringAfterLast('.', "").lowercase()) {
                "rwmod", "zip" -> pack(source, root, work, payload)
                "map" -> mapPackage(source, root, work, payload)
                "tmx" -> map(source, payload)
                "rwrereplay" -> {
                    val stem = ReplayArchive.sanitizeReplayStem(source.name)
                    val file = payload.resolve("$stem.rwrereplay")
                    copy(source.open(), file, 128)
                    require(ReplayArchive.load(file).identity.engineVersion == ReforgeVersion.DISPLAY_VERSION)
                    ManagedFile(ManagedKind.REPLAY, file)
                }
                else -> error("Unsupported file type")
            }
            val hazards = checked.map?.scriptHazards.orEmpty()
            if (hazards.isNotEmpty()) {
                val sealed = snapshot(payload)
                if (!confirmHazards(hazards)) throw ImportCancelled()
                require(sealed == snapshot(payload)) { "Staged file changed during review" }
            }
            val parent = Files.createDirectories(root.resolve(checked.kind.folder))
            require(parent.toRealPath() == parent && Files.isDirectory(parent, NOFOLLOW_LINKS))
            val target = parent.resolve("import-" + UUID.randomUUID())
            val published = target.resolve(checked.file.fileName)
            check(!Thread.currentThread().isInterrupted)
            Files.move(checked.file.parent, target, ATOMIC_MOVE)
            try {
                // Resource identities include absolute paths. Bind the final generation before UI publication.
                val resource = if (checked.kind == ManagedKind.RESOURCE) checkResource(published) else null
                return checked.copy(file = published, resource = resource)
            } catch (failure: Throwable) {
                removeTree(target)
                throw failure
            }
        } finally {
            removeTree(work)
        }
    }

    private fun pack(source: ExternalDocument, root: Path, work: Path, payload: Path): ManagedFile {
        val isZip = source.name.endsWith(".zip", ignoreCase = true)
        val archive = work.resolve(if (isZip) "source.zip" else "source.rwmod")
        copy(source.open(), archive, if (isZip) 128 else 512)
        val allowedManifests = if (isZip) ManagedArchive.PACK_MANIFEST_NAMES + ManagedArchive.MAP_MANIFEST_NAMES
        else ManagedArchive.PACK_MANIFEST_NAMES
        val entry = ManagedArchive.extract(archive, payload, manifestNames = allowedManifests)
        val manifest = if (!isZip && Files.isDirectory(entry, NOFOLLOW_LINKS)) {
            val title = source.name.substringBeforeLast('.')
            Files.write(entry.resolve("mod-info.txt"), "[mod]\ntitle: $title\n".toByteArray(), CREATE_NEW)
        } else entry
        if (isZip && manifest.fileName.toString() == "map.json") {
            removeTree(payload)
            Files.createDirectory(payload)
            return validateAndStageMapPackage(archive, source.name.dropLast(4), root, work, payload)
        }
        require(Files.size(manifest) in 1..1048576)
        val loaded = ContentLoader.loadContentPack(manifest)
        if (loaded is ContentResult.Success) {
            val id = loaded.value.id
            if (id == DefaultBaseContentPack.ID || id in contentIds) throw DuplicatePack()
            return ManagedFile(ManagedKind.CONTENT, manifest, id)
        }
        if (manifest.fileName.toString() == "mod-info.txt" && loaded is ContentResult.Failure)
            throw IllegalArgumentException(loaded.error.describe())
        val id = inspectResource(manifest).metadata.id.value
        if (id in resourceIds) throw DuplicatePack()
        return ManagedFile(ManagedKind.RESOURCE, manifest, id)
    }

    private fun mapPackage(source: ExternalDocument, root: Path, work: Path, payload: Path): ManagedFile {
        val stem = source.name.dropLast(4)
        ManagedArchive.checkName(stem)
        val archive = work.resolve("source.map")
        copy(source.open(), archive, 64)
        return validateAndStageMapPackage(archive, stem, root, work, payload)
    }

    private fun validateAndStageMapPackage(archive: Path, rawStem: String, root: Path, work: Path, payload: Path): ManagedFile {
        ManagedArchive.checkName(rawStem)
        require(Files.size(archive) <= ManagedArchive.MAP_PACKAGE_MAX_BYTES)
        val verifyStage = Files.createTempDirectory(work, "verify-map-")
        val pkg = try {
            val manifest = ManagedArchive.extract(
                archive = archive,
                stage = verifyStage,
                maxEntries = ManagedArchive.MAP_PACKAGE_MAX_ENTRIES,
                maxBytes = ManagedArchive.MAP_PACKAGE_MAX_BYTES,
                manifestNames = ManagedArchive.MAP_MANIFEST_NAMES,
            )
            require(Files.size(manifest) in 1..1048576)
            // Validate directly from extracted directory (single extraction, zero redundant disk unzip).
            val loaded = ContentLoader.loadMapPackage(manifest)
            require(loaded is ContentResult.Success) {
                if (loaded is ContentResult.Failure) loaded.error.describe() else "Invalid .map package"
            }
            loaded.value
        } finally {
            removeTree(verifyStage)
        }
        val existingIds = mapIds + collectExistingManagedMapIds(root.resolve(ManagedKind.MAP.folder))
        if (pkg.id in existingIds) throw DuplicatePack()
        val target = payload.resolve("$rawStem.map")
        Files.copy(archive, target)
        return ManagedFile(ManagedKind.MAP, target, id = pkg.id, map = pkg.defaultSubWorld.map)
    }

    private fun collectExistingManagedMapIds(mapsDir: Path): Set<String> {
        val ids = HashSet<String>()
        for (entry in managedFiles(mapsDir, ".map")) {
            val id = readManagedMapPackageId(entry) ?: continue
            ids.add(id)
        }
        return ids
    }

    private fun readManagedMapPackageId(entry: Path): String? = runCatching {
        val jsonText = if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
            val manifest = entry.resolve("map.json")
            if (!Files.isRegularFile(manifest, NOFOLLOW_LINKS) || Files.size(manifest) > 1048576L) return null
            String(Files.readAllBytes(manifest), Charsets.UTF_8)
        } else {
            java.util.zip.ZipFile(entry.toFile()).use { zip ->
                val manifestEntry = zip.entries().asSequence().firstOrNull { ze ->
                    !ze.isDirectory && (ze.name == "map.json" || ze.name.endsWith("/map.json") && ze.name.count { it == '/' } == 1)
                } ?: return null
                if (manifestEntry.size > 1048576L) return null
                zip.getInputStream(manifestEntry).use { String(it.readBytes(), Charsets.UTF_8) }
            }
        }
        org.hjson.JsonValue.readJSON(jsonText).takeIf { it.isObject }
            ?.asObject()?.get("id")?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun map(source: ExternalDocument, payload: Path): ManagedFile {
        MissionMapNotice.rejectedImport = null
        val stem = source.name.dropLast(4)
        ManagedArchive.checkName(stem)
        val file = payload.resolve("$stem.tmx")
        copy(source.open(), file, 8)
        source.thumbnail?.invoke()?.let { stream ->
            val image = payload.resolve("${stem}_map.png")
            copy(stream, image, 4)
            val size = PngImages.inspect(Files.readAllBytes(image), allowRgb = true)
            require(size.width <= 1024 && size.height <= 1024)
        }
        val loaded = ContentLoader.loadMap(file, TmxSkirmishScenarioBuilder.tilesetFallbackRoots(original))
        if (loaded is ContentResult.Failure) {
            if (MissionMapNotice.waveError(loaded.error)) MissionMapNotice.rejectedImport = file.fileName.toString()
            error(loaded.error.describe())
        }
        require(loaded is ContentResult.Success)
        return ManagedFile(ManagedKind.MAP, file, map = loaded.value)
    }

    private fun copy(stream: InputStream, file: Path, limitMiB: Int) {
        stream.use { input ->
            Files.newOutputStream(file, CREATE_NEW).use { out ->
                var left = limitMiB * 1024 * 1024
                val buffer = ByteArray(32768)
                while (true) {
                    check(!Thread.currentThread().isInterrupted)
                    val bytes = input.read(buffer)
                    if (bytes == -1) break
                    require(bytes in 1..left)
                    left -= bytes
                    out.write(buffer, 0, bytes)
                }
            }
        }
    }

    private fun snapshot(payload: Path): Map<String, List<Byte>> {
        require(payload.toRealPath() == payload && Files.isDirectory(payload, NOFOLLOW_LINKS))
        return Files.newDirectoryStream(payload).use { files ->
            files.associate { file ->
                require(Files.isRegularFile(file, NOFOLLOW_LINKS))
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                Files.newInputStream(file).use { stream ->
                    val buffer = ByteArray(32768)
                    while (true) {
                        val n = stream.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
                file.fileName.toString() to digest.digest().toList()
            }
        }
    }

    private fun removeTree(owned: Path) {
        Files.walk(owned).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
}
