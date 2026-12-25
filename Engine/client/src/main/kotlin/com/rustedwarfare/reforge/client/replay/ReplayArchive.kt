package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.bundleName
import com.rustedwarfare.reforge.client.desktopEnvironment
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import com.rustedwarfare.reforge.client.jsonFields
import com.rustedwarfare.reforge.client.save.ReplayLaunchSummary
import com.rustedwarfare.reforge.client.save.readLaunchSummary
import com.rustedwarfare.reforge.core.sim.replay.ReplayHeader
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue
import org.hjson.Stringify
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal enum class ReplayCompatibilityStatus {
    COMPATIBLE,
    ENGINE_VERSION_MISMATCH,
    CONTENT_PACK_MISMATCH,
    MAP_MISSING,
    CORRUPTED,
}

internal data class ReplayListEntry(
    val file: Path,
    val displayName: String,
    val header: ReplayHeader?,
    val launch: ReplayLaunchSummary?,
    val recordedEpochMillis: Long,
    val sizeBytes: Long,
    val status: ReplayCompatibilityStatus,
    val isAutoPool: Boolean,
    val isImported: Boolean,
    val isLocked: Boolean,
    val hasCamSidecar: Boolean,
    val isUserPreserved: Boolean,
)

/**
 * Tiered replay archive managing the auto-recorded rolling pool (default `20` matches) and the
 * user-preserved library (renamed, externally imported, manually locked, or accompanied by a
 * `<base>.cam.json` director sidecar — 100% exempt from rolling eviction) with atomic sidecar
 * synchronization (`ENG-P041-001` / `ADR-031 §8`).
 */
internal class ReplayArchive(
    private val diagnostics: Path,
    private val hardware: BootstrapScreen.Environment = desktopEnvironment(),
    private val autoRetentionLimit: Int = DEFAULT_AUTO_RETENTION,
) {
    init {
        require(autoRetentionLimit > 0)
    }

    internal val root: Path = diagnostics.resolveSibling("replays")
    internal val exportsDir: Path = diagnostics.resolveSibling("replay-exports")
    private val locksFile: Path = root.resolve("replay-locks.json")
    private val autoPattern = Regex("[0-9]{13}-[0-9a-f-]{36}[.]rwrereplay")

    private fun history(): List<Path> {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(root).use { files ->
            files.filter { autoPattern.matches(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
        }
    }

    internal fun summary(file: Path): Path =
        diagnostics.resolve(stripReplaySuffix(file.fileName.toString()) + SUMMARY_SUFFIX)

    private fun lockKey(file: Path): String {
        val normRoot = root.toAbsolutePath().normalize()
        val normFile = file.toAbsolutePath().normalize()
        require(normFile.startsWith(normRoot)) { "Replay path outside archive root" }
        return normRoot.relativize(normFile).toString().replace('\\', '/')
    }

    private fun readLockedKeys(): MutableSet<String> {
        if (!Files.isRegularFile(locksFile, NOFOLLOW_LINKS)) return LinkedHashSet()
        return runCatching {
            val text = String(Files.readAllBytes(locksFile), Charsets.UTF_8)
            val parsed = JsonValue.readJSON(text).asObject()
            val arr = parsed.get("locked")?.asArray() ?: return@runCatching LinkedHashSet()
            val out = LinkedHashSet<String>(arr.size())
            for (v in arr) {
                if (v.isString && v.asString().isNotBlank()) out.add(v.asString())
            }
            out
        }.getOrElse { LinkedHashSet() }
    }

    private fun writeLockedKeys(keys: Set<String>) {
        if (keys.isEmpty()) {
            Files.deleteIfExists(locksFile)
            return
        }
        val arr = JsonArray()
        for (k in keys.sorted()) arr.add(k)
        val obj = JsonObject().add("formatVersion", 1).add("locked", arr)
        publishFile(locksFile) { tmp ->
            Files.write(tmp, obj.toString(Stringify.PLAIN).toByteArray(Charsets.UTF_8))
        }
    }

    fun isLocked(file: Path): Boolean = runCatching { lockKey(file) in readLockedKeys() }.getOrDefault(false)

    fun setLocked(file: Path, locked: Boolean): Boolean {
        val checked = requireManagedReplay(file)
        val key = lockKey(checked)
        val keys = readLockedKeys()
        val changed = if (locked) keys.add(key) else keys.remove(key)
        if (changed) writeLockedKeys(keys)
        return locked
    }

    fun isImported(file: Path): Boolean {
        val normRoot = root.toAbsolutePath().normalize()
        val normParent = file.toAbsolutePath().normalize().parent
        return normParent != null && normParent != normRoot && normParent.startsWith(normRoot)
    }

    fun isAutoNamed(file: Path): Boolean =
        !isImported(file) && autoPattern.matches(file.fileName.toString())

    fun hasCamSidecar(file: Path): Boolean =
        Files.isRegularFile(sidecarCamPath(file), NOFOLLOW_LINKS)

    fun isUserPreserved(file: Path, lockedKeys: Set<String>? = null): Boolean {
        if (isImported(file)) return true
        if (!autoPattern.matches(file.fileName.toString())) return true
        if (hasCamSidecar(file)) return true
        val keys = lockedKeys ?: readLockedKeys()
        return runCatching { lockKey(file) in keys }.getOrDefault(false)
    }

    private fun publishFile(target: Path, write: (Path) -> Unit): Path {
        Files.createDirectories(target.parent)
        val tmp = Files.createTempFile(target.parent, "pending-", ".tmp")
        try {
            write(tmp)
            return moveAtomically(tmp, target)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun moveAtomically(source: Path, target: Path): Path = try {
        Files.move(source, target, REPLACE_EXISTING, ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, target, REPLACE_EXISTING)
    }

    private fun requireManagedReplay(file: Path): Path {
        val normRoot = root.toAbsolutePath().normalize()
        val norm = file.toAbsolutePath().normalize()
        require(norm.startsWith(normRoot)) { "Replay file outside archive root" }
        require(norm.fileName.toString().endsWith(REPLAY_SUFFIX, ignoreCase = true)) { "Not a replay file" }
        require(Files.isRegularFile(norm, NOFOLLOW_LINKS)) { "Replay file missing" }
        return norm
    }

    internal fun store(profiler: LiveHotspotProfiler, tape: ReplayTape?): Path? {
        val ledger = profiler.writeManagedSummary(if (tape == null) diagnostics.resolve("unpaired") else diagnostics)
        return if (tape == null) null else publish(ledger, tape)
    }

    internal fun storeDirect(tape: ReplayTape): Path {
        Files.createDirectories(root)
        val key = "${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}"
        val target = root.resolve("$key$REPLAY_SUFFIX")
        publishFile(target) { Files.write(it, tape.encode()) }
        evictAutoPoolOverflow(protectedFile = target)
        return target
    }

    private fun publish(ledger: Path, tape: ReplayTape): Path {
        val key = ledger.fileName.toString().removeSuffix(SUMMARY_SUFFIX)
        val target = root.resolve("$key$REPLAY_SUFFIX")
        require(autoPattern.matches(target.fileName.toString()) && summary(target) == ledger)
        publishFile(target) { Files.write(it, tape.encode()) }
        evictAutoPoolOverflow(protectedFile = target)
        return target
    }

    private fun evictAutoPoolOverflow(protectedFile: Path) {
        val lockedKeys = readLockedKeys()
        val keepOthers = (autoRetentionLimit - 1).coerceAtLeast(0)
        history()
            .filter { it != protectedFile && !isUserPreserved(it, lockedKeys) }
            .drop(keepOthers)
            .forEach { old -> Files.deleteIfExists(old) }
    }

    fun allReplayFiles(): List<Path> {
        val out = ArrayList<Path>()
        if (Files.isDirectory(root, NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(root).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    if (name.endsWith(REPLAY_SUFFIX, ignoreCase = true) && Files.isRegularFile(entry, NOFOLLOW_LINKS)) {
                        out.add(entry)
                    }
                }
            }
            out.addAll(com.rustedwarfare.reforge.client.assets.managedFiles(root, REPLAY_SUFFIX))
        }
        return out.sortedByDescending {
            runCatching { Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toMillis() }.getOrDefault(0L)
        }
    }

    /**
     * Scans all replays in the archive using [ReplayTape.scanHeader] (millisecond prefix read;
     * never decodes full frame streams or embedded keyframes). Corrupt or incompatible files are
     * safely flagged without aborting list enumeration.
     */
    fun scanEntries(
        expectedEngineVersion: String,
        expectedContentHash: String?,
        mapAvailable: (ReplayHeader) -> Boolean,
    ): List<ReplayListEntry> {
        val lockedKeys = readLockedKeys()
        val files = allReplayFiles()
        val entries = ArrayList<ReplayListEntry>(files.size)
        for (file in files) {
            val mtime = runCatching { Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis() }.getOrDefault(0L)
            val size = runCatching { Files.size(file) }.getOrDefault(0L)
            val imported = isImported(file)
            val autoNamed = isAutoNamed(file)
            val locked = runCatching { lockKey(file) in lockedKeys }.getOrDefault(false)
            val hasCam = hasCamSidecar(file)
            val preserved = imported || !autoNamed || locked || hasCam
            val stem = stripReplaySuffix(file.fileName.toString())

            val header = runCatching { ReplayTape.scanHeader(file) }.getOrNull()
            if (header == null) {
                entries.add(
                    ReplayListEntry(
                        file = file,
                        displayName = stem,
                        header = null,
                        launch = null,
                        recordedEpochMillis = mtime,
                        sizeBytes = size,
                        status = ReplayCompatibilityStatus.CORRUPTED,
                        isAutoPool = autoNamed && !preserved,
                        isImported = imported,
                        isLocked = locked,
                        hasCamSidecar = hasCam,
                        isUserPreserved = preserved,
                    ),
                )
                continue
            }
            val launchSummary = runCatching { header.readLaunch { readLaunchSummary() } }.getOrNull()
            val status = when {
                header.identity.engineVersion != expectedEngineVersion -> ReplayCompatibilityStatus.ENGINE_VERSION_MISMATCH
                expectedContentHash != null && header.identity.contentHash != expectedContentHash -> ReplayCompatibilityStatus.CONTENT_PACK_MISMATCH
                !header.hasEmbeddedMap && !mapAvailable(header) -> ReplayCompatibilityStatus.MAP_MISSING
                else -> ReplayCompatibilityStatus.COMPATIBLE
            }
            val displayName = if (autoNamed) {
                launchSummary?.mapDisplayName?.takeIf { it.isNotBlank() } ?: header.identity.mapId
            } else {
                stem
            }
            entries.add(
                ReplayListEntry(
                    file = file,
                    displayName = displayName,
                    header = header,
                    launch = launchSummary,
                    recordedEpochMillis = mtime,
                    sizeBytes = size,
                    status = status,
                    isAutoPool = autoNamed && !preserved,
                    isImported = imported,
                    isLocked = locked,
                    hasCamSidecar = hasCam,
                    isUserPreserved = preserved,
                ),
            )
        }
        return entries
    }

    /**
     * Atomically renames `<old>.rwrereplay` and synchronously renames its companion `<old>.cam.json`
     * sidecar and paired diagnostic hotspot summary (with rollback on partial failure), marking the
     * renamed replay as user-preserved.
     */
    fun rename(file: Path, newDisplayName: String): Path {
        val source = requireManagedReplay(file)
        val stem = sanitizeReplayStem(newDisplayName)
        val target = source.resolveSibling("$stem$REPLAY_SUFFIX")
        if (target == source) return source
        require(!Files.exists(target, NOFOLLOW_LINKS)) { "A replay named '$stem' already exists" }

        val oldCam = sidecarCamPath(source)
        val newCam = sidecarCamPath(target)
        val hadCam = Files.isRegularFile(oldCam, NOFOLLOW_LINKS)
        if (hadCam) require(!Files.exists(newCam, NOFOLLOW_LINKS)) { "Target .cam.json sidecar already exists" }

        val oldSummary = summary(source)
        val newSummary = summary(target)
        val hadSummary = Files.isRegularFile(oldSummary, NOFOLLOW_LINKS)

        val oldKey = lockKey(source)
        val movedMain = moveAtomically(source, target)
        var movedCam = false
        var movedSummary = false
        try {
            if (hadCam) {
                moveAtomically(oldCam, newCam)
                movedCam = true
            }
            if (hadSummary && oldSummary != newSummary) {
                moveAtomically(oldSummary, newSummary)
                movedSummary = true
            }
        } catch (failure: Exception) {
            if (movedSummary) runCatching { moveAtomically(newSummary, oldSummary) }
            if (movedCam) runCatching { moveAtomically(newCam, oldCam) }
            runCatching { moveAtomically(movedMain, source) }
            throw failure
        }

        val keys = readLockedKeys()
        if (keys.remove(oldKey)) {
            keys.add(lockKey(movedMain))
            writeLockedKeys(keys)
        }
        return movedMain
    }

    /**
     * Atomically deletes `<name>.rwrereplay` along with any companion `<name>.cam.json` sidecar
     * and paired hotspot summary, leaving zero orphan files or empty `import-*` folders.
     */
    fun delete(file: Path): Boolean {
        val source = requireManagedReplay(file)
        val key = lockKey(source)
        val cam = sidecarCamPath(source)
        val sum = summary(source)
        val parent = source.parent
        val wasImported = isImported(source)

        val deletedMain = Files.deleteIfExists(source)
        Files.deleteIfExists(cam)
        Files.deleteIfExists(sum)

        val keys = readLockedKeys()
        if (keys.remove(key)) writeLockedKeys(keys)

        if (wasImported && parent != null && Files.isDirectory(parent, NOFOLLOW_LINKS)) {
            val isEmpty = Files.newDirectoryStream(parent).use { it.none() }
            if (isEmpty) Files.deleteIfExists(parent)
        }
        return deletedMain
    }

    /**
     * Player-facing single-file export producing a standalone `<name>.rwrereplay` (separate from
     * developer diagnostic `.zip` bundles) that can be directly re-imported or opened via `ACTION_VIEW`.
     */
    fun exportSingleReplay(file: Path, targetDir: Path = exportsDir): Path {
        val source = requireManagedReplay(file)
        val fileName = source.fileName.toString()
        Files.createDirectories(targetDir)
        val destination = targetDir.resolve(fileName)
        return publishFile(destination) { tmp ->
            Files.copy(source, tmp, REPLACE_EXISTING)
        }
    }

    /**
     * Exports the companion `<base>.cam.json` director sidecar independently without ever touching
     * the companion `.rwrereplay` binary file (`ENG-P041-003`).
     */
    fun exportCamSidecar(replayFile: Path, targetDir: Path = exportsDir): Path? {
        val source = requireManagedReplay(replayFile)
        val cam = sidecarCamPath(source)
        if (!Files.isRegularFile(cam, NOFOLLOW_LINKS)) return null
        Files.createDirectories(targetDir)
        val destination = targetDir.resolve(cam.fileName.toString())
        return publishFile(destination) { tmp ->
            Files.copy(cam, tmp, REPLACE_EXISTING)
        }
    }

    /**
     * Validates and atomically installs a `.cam.json` director sidecar paired with [replayFile],
     * automatically exempting the paired replay from auto-pool eviction (`ENG-P041-003`).
     */
    fun importCamSidecar(replayFile: Path, rawJson: String): Path {
        val source = requireManagedReplay(replayFile)
        val parsed = ReplayDirectorTrack.decodeJson(rawJson)
        return ReplayDirectorTrack.saveSidecar(source, parsed)
    }

    fun latest(): Path = history().firstOrNull { Files.isRegularFile(summary(it), NOFOLLOW_LINKS) }
        ?: throw IllegalStateException("No recent recording")

    fun latestPlayable(): Path {
        val all = allReplayFiles()
        return all.firstOrNull() ?: error("No playable recording")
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
            files.filter {
                it != exported && Files.isRegularFile(it, NOFOLLOW_LINKS) &&
                    BootstrapScreen.Environment.isBundleName(it.fileName.toString())
            }
                .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
                .drop(9).forEach { Files.deleteIfExists(it) }
        }
        return exported
    }

    companion object {
        const val DEFAULT_AUTO_RETENTION: Int = 20
        const val REPLAY_SUFFIX: String = ".rwrereplay"
        const val CAM_SIDECAR_SUFFIX: String = ".cam.json"
        private const val SUMMARY_SUFFIX: String = "-hotspot-summary.json"
        private val RESERVED_WINDOWS_NAMES = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        )

        fun stripReplaySuffix(fileName: String): String =
            if (fileName.endsWith(REPLAY_SUFFIX, ignoreCase = true)) {
                fileName.dropLast(REPLAY_SUFFIX.length)
            } else {
                fileName
            }

        fun sidecarCamPath(replayFile: Path): Path {
            val base = stripReplaySuffix(replayFile.fileName.toString())
            return replayFile.resolveSibling(base + CAM_SIDECAR_SUFFIX)
        }

        fun sanitizeReplayStem(raw: String): String {
            var trimmed = raw.trim()
            if (trimmed.endsWith(REPLAY_SUFFIX, ignoreCase = true)) {
                trimmed = trimmed.dropLast(REPLAY_SUFFIX.length).trim()
            }
            require(trimmed.isNotEmpty() && trimmed.length <= 80) { "Replay name must be 1..80 characters" }
            require(!trimmed.contains("..")) { "Replay name cannot contain '..'" }
            require(!trimmed.startsWith('.') && !trimmed.endsWith('.')) { "Replay name cannot start or end with '.'" }
            for (ch in trimmed) {
                require(!ch.isISOControl() && ch !in "/\\:*?\"<>|") { "Replay name contains illegal character" }
            }
            require(trimmed.uppercase(Locale.ROOT) !in RESERVED_WINDOWS_NAMES) { "Reserved filename" }
            return trimmed
        }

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
