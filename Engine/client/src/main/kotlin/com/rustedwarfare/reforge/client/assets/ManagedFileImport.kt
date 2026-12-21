package com.rustedwarfare.reforge.client.assets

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

/** No host file path or URI reaches the pack readers. Openers run on the import worker. */
class ExternalDocument(
    val name: String,
    val open: () -> InputStream,
    val thumbnail: (() -> InputStream?)? = null,
)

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

internal fun managedFiles(root: Path, suffix: String): List<Path> {
    if (!Files.isDirectory(root, NOFOLLOW_LINKS) || root.toRealPath() != root) return emptyList()
    return Files.newDirectoryStream(root, "import-*").use { entries ->
        entries.filter { Files.isDirectory(it, NOFOLLOW_LINKS) && it.toRealPath() == it }.mapNotNull { dir ->
            Files.newDirectoryStream(dir).use { files ->
                files.singleOrNull { it.fileName.toString().endsWith(suffix) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
            }
        }.sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
    }
}

internal class DuplicatePack : IllegalArgumentException()

internal class ManagedFileImport(
    private val library: Path,
    private val original: Path?,
    private val checkResource: (Path) -> PreparedImagePack,
    private val contentIds: Set<String> = emptySet(),
    private val resourceIds: Set<String> = emptySet(),
    private val inspectResource: (Path) -> PreparedImagePack = checkResource,
) {
    fun receive(source: ExternalDocument): ManagedFile {
        ManagedArchive.checkName(source.name)
        val root = Files.createDirectories(library).toRealPath()
        val work = Files.createTempDirectory(root, ".incoming-")
        try {
            val payload = Files.createDirectory(work.resolve("payload"))
            val checked = when (source.name.substringAfterLast('.', "").lowercase()) {
                "rwmod", "zip" -> pack(source, work, payload)
                "tmx" -> map(source, payload)
                "rwrereplay" -> {
                    val file = payload.resolve("match.rwrereplay")
                    copy(source.open(), file, 128)
                    require(ReplayArchive.load(file).identity.engineVersion == ReforgeVersion.DISPLAY_VERSION)
                    ManagedFile(ManagedKind.REPLAY, file)
                }
                else -> error("Unsupported file type")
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

    private fun pack(source: ExternalDocument, work: Path, payload: Path): ManagedFile {
        val archive = work.resolve("source.zip")
        copy(source.open(), archive, 128)
        val manifest = ManagedArchive.extract(archive, payload)
        require(Files.size(manifest) in 1..1048576)
        val loaded = ContentLoader.loadContentPack(manifest)
        if (loaded is ContentResult.Success) {
            val id = loaded.value.id
            if (id == DefaultBaseContentPack.ID || id in contentIds) throw DuplicatePack()
            return ManagedFile(ManagedKind.CONTENT, manifest, id)
        }
        val id = inspectResource(manifest).metadata.id.value
        if (id in resourceIds) throw DuplicatePack()
        return ManagedFile(ManagedKind.RESOURCE, manifest, id)
    }

    private fun map(source: ExternalDocument, payload: Path): ManagedFile {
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

    private fun removeTree(owned: Path) {
        Files.walk(owned).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }
}
