package com.rustedwarfare.reforge.pc

import com.rustedwarfare.reforge.client.assets.BundledVisualPipeline
import com.rustedwarfare.reforge.client.assets.PreparedVisualAssets
import com.rustedwarfare.reforge.client.assets.VisualAssetSelection
import com.rustedwarfare.reforge.client.assets.VisualAssetSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW

/** Only packaged, repository-authored images. Delegates manifest indexing & slot binding to [BundledVisualPipeline]. */
internal class PcPlaceholderVisualAssets {
    fun prepare(selection: VisualAssetSelection): PreparedVisualAssets {
        require(selection.source == VisualAssetSource.PLACEHOLDER)
        checkVisualCancellation()
        val paths = verifiedShared()
        return BundledVisualPipeline.buildPreparedPlaceholderVisuals(
            selection = selection,
            manifest = parsedManifest,
            outputsById = paths.outputs,
            identity = parsedManifest.manifestSha256 + "/" + paths.generation.fileName,
            validate = paths::verify,
        )
    }

    companion object {
        private val reader = BundledVisualPipeline.classpathReader(PcPlaceholderVisualAssets::class.java)
        private val parsedManifest by lazy {
            BundledVisualPipeline.parsePlaceholderManifest(reader.readBytes("/visuals/placeholder/manifest.json"))
        }
        @Volatile private var cached: PcPreparedVisualAssets? = null

        @Synchronized
        private fun verifiedShared(): PcPreparedVisualAssets {
            cached?.let { existing ->
                try {
                    existing.verify()
                    return existing
                } catch (_: Exception) {
                    cached = null
                }
            }
            return extract().also { cached = it }
        }

        private fun extract(): PcPreparedVisualAssets {
            val root = Files.createTempDirectory("reforge-placeholder-").toAbsolutePath().normalize()
            val owned = mutableListOf(root)
            val identities = linkedMapOf<String, CachedVisualImage>()
            try {
                val extracted = BundledVisualPipeline.extractPlaceholders(
                    reader = reader,
                    sink = object : BundledVisualPipeline.ExtractedFileSink {
                        override fun writeVerified(relativePath: String, bytes: ByteArray, expectedSha256: String): Path {
                            val target = root.resolve(relativePath).normalize()
                            require(target.startsWith(root) && target.parent.parent == root) {
                                "PREPARE_FAILED: invalid placeholder path"
                            }
                            if (Files.notExists(target.parent)) {
                                Files.createDirectory(target.parent)
                                owned.add(target.parent)
                            }
                            Files.write(target, bytes, CREATE_NEW)
                            owned.add(target)
                            return target
                        }
                    },
                    checkCancellation = ::checkVisualCancellation,
                )
                for (entry in extracted.manifest.files) {
                    identities[entry.id] = CachedVisualImage(entry.bytes, entry.width, entry.height, entry.sha256)
                }
                return PcPreparedVisualAssets(root, extracted.pathsById, identities).also {
                    it.verify()
                    owned.forEach { path -> path.toFile().deleteOnExit() }
                }
            } catch (failure: Exception) {
                for (path in owned.asReversed()) {
                    try {
                        Files.deleteIfExists(path)
                    } catch (cleanup: Exception) {
                        failure.addSuppressed(cleanup)
                    }
                }
                throw failure
            }
        }
    }
}
