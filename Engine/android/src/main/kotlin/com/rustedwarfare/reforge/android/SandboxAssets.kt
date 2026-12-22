package com.rustedwarfare.reforge.android

import android.content.res.AssetManager
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import java.io.File
import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import com.rustedwarfare.reforge.client.assets.BundledVisualPipeline.sha256Hex
import java.nio.file.StandardCopyOption

internal object SandboxAssets {
    fun copy(assets: AssetManager, destination: File, generation: String? = null) {
        if (generation == null) SandboxAssetFiles.install(destination.toPath(), collectAssets(assets))
        else install(destination.toPath(), generation) { collectAssets(assets) }
    }

    internal fun install(target: Path, generation: String, load: () -> Map<String, ByteArray>) {
        val stamp = target.resolveSibling(".${target.fileName}.sha256")
        val digest = sha256Hex(generation.toByteArray())
        val keys = SandboxAssetFiles.paths().sorted()
        val previous = stamp.resolveSibling(stamp.fileName.toString() + ".previous")
        fun snapshot(path: Path): List<String>? {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) != (keys.size + 1) * 65L) return null
            return Files.readAllLines(path).takeIf { it.size == keys.size + 1 }
        }
        val current = snapshot(stamp)
        if (current?.first() == digest && Files.isDirectory(target, NOFOLLOW_LINKS) &&
            Files.isRegularFile(target.resolve(DefaultBaseContentPack.LEGACY_ANDROID_ASSET_SUBPATH).resolve("sandbox.properties"), NOFOLLOW_LINKS)
        ) return
        val payload = load()
        checkLaunch()
        // During recovery each file must match either the last installed APK or the new payload.
        if (current != null) Files.move(stamp, previous, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        val old = keys.zip(snapshot(previous)?.drop(1).orEmpty()).toMap()
        SandboxAssetFiles.install(target, payload) { name, bytes -> old[name] == sha256Hex(bytes) }
        val hashes = keys.map { sha256Hex(payload.getValue(it)) }
        publishStamp(stamp, (listOf(digest) + hashes).joinToString("\n"))
        Files.deleteIfExists(previous)
    }

    private fun collectAssets(assets: AssetManager): Map<String, ByteArray> {
        val expected = SandboxAssetFiles.paths()
        val payload = linkedMapOf<String, ByteArray>()
        fun collect(relative: String) {
            checkLaunch()
            val source = if (relative.isEmpty()) "p001" else "p001/$relative"
            val children = checkNotNull(assets.list(source))
            if (children.isEmpty()) {
                check(relative in expected) { "Unknown sandbox asset: $relative" }
                payload[relative] = assets.open(source).use { it.readBytes() }
            } else {
                check(relative.isEmpty() || expected.any { it.startsWith("$relative/") }) {
                    "Unknown sandbox asset directory: $relative"
                }
                children.forEach { collect(if (relative.isEmpty()) it else "$relative/$it") }
            }
        }
        collect("")
        check(payload.keys == expected) { "Expected the exact owned sandbox assets" }
        return payload
    }
}
