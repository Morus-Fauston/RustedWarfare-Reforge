package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.desktopEnvironment
import com.rustedwarfare.reforge.client.bundleName
import com.rustedwarfare.reforge.client.jsonFields
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Only manage files paired with the profiler's opaque game key. Never follow archive-supplied paths. */
internal class ReplayArchive(
    private val diagnostics: Path,
    private val hardware: BootstrapScreen.Environment = desktopEnvironment(),
) {
    private val root = diagnostics.resolveSibling("replays")
    private val pattern = Regex("[0-9]{13}-[0-9a-f-]{36}[.]rwrereplay")

    private fun history() = Files.newDirectoryStream(root).use { files ->
        files.filter { pattern.matches(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
            .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
    }

    private fun summary(file: Path): Path =
        diagnostics.resolve(file.fileName.toString().removeSuffix(".rwrereplay") + "-hotspot-summary.json")

    private fun publishFile(target: Path, write: (Path) -> Unit): Path {
        Files.createDirectories(target.parent)
        val tmp = Files.createTempFile(target.parent, "pending-", ".tmp")
        try {
            write(tmp)
            return try {
                Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp, target, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    internal fun store(profiler: LiveHotspotProfiler, tape: ReplayTape?): Path? {
        val ledger = profiler.writeManagedSummary(if (tape == null) diagnostics.resolve("unpaired") else diagnostics)
        return if (tape == null) null else publish(ledger, tape)
    }

    private fun publish(ledger: Path, tape: ReplayTape): Path {
        val key = ledger.fileName.toString().removeSuffix("-hotspot-summary.json")
        val target = root.resolve("$key.rwrereplay")
        require(pattern.matches(target.fileName.toString()) && summary(target) == ledger)
        publishFile(target) { Files.write(it, tape.encode()) }
        history().filter { it != target }.drop(9).forEach { Files.deleteIfExists(it) }
        return target
    }

    fun latest(): Path = history().firstOrNull { Files.isRegularFile(summary(it), NOFOLLOW_LINKS) }
        ?: throw IllegalStateException("No recent recording")

    fun latestPlayable(): Path {
        val local = runCatching { latest() }.getOrNull()
        val imported = com.rustedwarfare.reforge.client.assets.managedFiles(root, ".rwrereplay").firstOrNull()
        return listOfNotNull(imported, local).maxByOrNull { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
            ?: error("No playable recording")
    }

    fun exportLatest(): Path = export(latest())

    fun export(file: Path, benchmark: com.rustedwarfare.reforge.client.SeaBenchmark? = null, thermal: Int? = null): Path {
        require(file in history())
        val replay = load(file)
        val ledger = summary(file)
        require(Files.isRegularFile(ledger, NOFOLLOW_LINKS) && Files.size(ledger) in 1..4_194_304)
        val json = Files.readAllBytes(ledger)
        val os = when {
            System.getProperty("java.vm.name") == "Dalvik" -> "Android"
            System.getProperty("os.name").startsWith("Windows") -> "Windows"
            else -> "Other"
        }
        val cores = Runtime.getRuntime().availableProcessors()
        val benchmarkFields = benchmark?.environment(thermal).orEmpty()
        val environment = """{"os":"$os","processors":$cores,${hardware.jsonFields()},"step":${replay.lastStep},"commands":${replay.commandCount}$benchmarkFields}"""
        val exported = publishFile(diagnostics.resolve(hardware.bundleName())) { tmp ->
            ZipOutputStream(Files.newOutputStream(tmp).buffered()).use { zip ->
                fun entry(name: String, bytes: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                entry("match.rwrereplay", replay.encode())
                entry("hotspot-summary.json", json)
                entry("environment.json", environment.toByteArray())
            }
        }
        Files.newDirectoryStream(diagnostics).use { files ->
            files.filter { it != exported && Files.isRegularFile(it, NOFOLLOW_LINKS) &&
                BootstrapScreen.Environment.isBundleName(it.fileName.toString()) }
                .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
                .drop(9).forEach { Files.deleteIfExists(it) }
        }
        return exported
    }

    companion object {
        fun load(file: Path): ReplayTape {
            require(Files.isRegularFile(file, NOFOLLOW_LINKS))
            Files.newInputStream(file).use {
                val size = Files.size(file)
                require(size in 1..134_217_728)
                val bytes = ByteArray(size.toInt())
                java.io.DataInputStream(it).readFully(bytes)
                require(it.read() == -1)
                return ReplayTape.decode(bytes)
            }
        }
    }
}
