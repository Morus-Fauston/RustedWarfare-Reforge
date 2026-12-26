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
import java.util.UUID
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
    val mapDisplayName: String? = null,
)

/**
 * Tiered replay archive managing the auto-recorded rolling pool (default `20` matches) and the
 * user-preserved library (renamed, externally imported, manually locked, or accompanied by a
 * `<base>.cam.json` director sidecar — 100% exempt from rolling eviction) with same-volume
 * transactional multi-file synchronization.
 */
internal class ReplayArchive(
    private val diagnostics: Path,
    private val hardware: BootstrapScreen.Environment = desktopEnvironment(),
    private val autoRetentionLimit: Int = DEFAULT_AUTO_RETENTION,
) {
    init {
        require(autoRetentionLimit > 0)
    }

    internal data class RetentionMetadata(
        val locked: LinkedHashSet<String>,
        val preserved: LinkedHashSet<String>,
        val corrupted: Boolean,
    )

    internal val root: Path = diagnostics.resolveSibling("replays")
    internal val exportsDir: Path = diagnostics.resolveSibling("replay-exports")
    private val locksFile: Path = root.resolve("replay-locks.json")
    private val autoPattern = Regex("[0-9]{13}-[0-9a-f-]{36}[.]rwrereplay")

    internal var transactionStepHookForTest: ((String) -> Unit)? = null
    internal var forceNonAtomicMoveForTest: Boolean = false
    internal var lastEvictionFailureForTest: Throwable? = null
        private set

    private fun invokeStepHook(step: String) {
        transactionStepHookForTest?.invoke(step)
    }

    val isLockMetadataCorrupted: Boolean
        get() = readRetentionMetadata().corrupted

    private fun history(): List<Path> {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(root).use { files ->
            files.filter { autoPattern.matches(it.fileName.toString()) && Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }
        }
    }

    internal fun summary(file: Path): Path {
        val stem = stripReplaySuffix(file.fileName.toString())
        if (isImported(file)) {
            val slotDir = file.toAbsolutePath().normalize().parent.fileName.toString()
            return diagnostics.resolve(IMPORTED_SUMMARY_SLOTS_DIR).resolve(slotDir).resolve(stem + SUMMARY_SUFFIX)
        }
        return diagnostics.resolve(stem + SUMMARY_SUFFIX)
    }

    private fun lockKey(file: Path): String {
        val normRoot = root.toAbsolutePath().normalize()
        val normFile = file.toAbsolutePath().normalize()
        require(normFile.startsWith(normRoot)) { "Replay path outside archive root" }
        return normRoot.relativize(normFile).toString().replace('\\', '/')
    }

    internal fun readRetentionMetadata(): RetentionMetadata {
        val unresolvedRecovery = ReplayArchiveTransactions.hasUnresolvedRecoveryState(root, locksFile)
        if (!Files.exists(locksFile, NOFOLLOW_LINKS)) {
            return RetentionMetadata(LinkedHashSet(), LinkedHashSet(), corrupted = unresolvedRecovery)
        }
        if (!Files.isRegularFile(locksFile, NOFOLLOW_LINKS)) {
            return RetentionMetadata(LinkedHashSet(), LinkedHashSet(), corrupted = true)
        }
        return runCatching {
            val text = String(Files.readAllBytes(locksFile), Charsets.UTF_8)
            val rootVal = JsonValue.readJSON(text)
            require(rootVal.isObject) { "Retention metadata root must be a JSON object" }
            val parsed = rootVal.asObject()
            val verVal = parsed.get("formatVersion")
            require(verVal != null && verVal.isNumber && verVal.asInt() == 1) {
                "Unsupported retention metadata formatVersion"
            }
            val lockedVal = parsed.get("locked")
            require(lockedVal != null && lockedVal.isArray) { "Missing or invalid 'locked' array" }
            val lockedArr = lockedVal.asArray()
            val lockedSet = LinkedHashSet<String>(lockedArr.size())
            for (v in lockedArr) {
                require(v.isString && v.asString().isNotBlank()) { "Invalid entry in 'locked'" }
                lockedSet.add(v.asString())
            }
            val preservedSet = LinkedHashSet<String>()
            val preservedVal = parsed.get("preserved")
            if (preservedVal != null) {
                require(preservedVal.isArray) { "Invalid 'preserved' array" }
                for (v in preservedVal.asArray()) {
                    require(v.isString && v.asString().isNotBlank()) { "Invalid entry in 'preserved'" }
                    preservedSet.add(v.asString())
                }
            }
            RetentionMetadata(lockedSet, preservedSet, corrupted = unresolvedRecovery)
        }.getOrElse {
            RetentionMetadata(LinkedHashSet(), LinkedHashSet(), corrupted = true)
        }
    }

    private fun requireHealthyRetentionMetadata(): RetentionMetadata {
        val meta = readRetentionMetadata()
        check(!meta.corrupted) { "Replay retention metadata is corrupted; refusing to overwrite lock state" }
        return meta
    }

    private fun encodeRetentionMetadataBytes(locked: Set<String>, preserved: Set<String>): ByteArray? {
        if (locked.isEmpty() && preserved.isEmpty()) return null
        val lockedArr = JsonArray().apply { locked.sorted().forEach(::add) }
        val obj = JsonObject().add("formatVersion", 1).add("locked", lockedArr)
        if (preserved.isNotEmpty()) {
            val presArr = JsonArray().apply { preserved.sorted().forEach(::add) }
            obj.add("preserved", presArr)
        }
        return obj.toString(Stringify.PLAIN).toByteArray(Charsets.UTF_8)
    }

    private fun writeRetentionMetadata(locked: Set<String>, preserved: Set<String>) {
        val bytes = encodeRetentionMetadataBytes(locked, preserved)
        if (bytes == null) {
            Files.deleteIfExists(locksFile)
            return
        }
        ReplayArchiveTransactions.publishFileSafely(
            target = locksFile,
            forceNonAtomic = forceNonAtomicMoveForTest,
            stepHook = transactionStepHookForTest,
            pendingMarkerDir = root,
        ) { tmp ->
            Files.write(tmp, bytes)
        }
    }

    fun isLocked(file: Path): Boolean {
        val meta = readRetentionMetadata()
        if (meta.corrupted) return false
        return runCatching { lockKey(file) in meta.locked }.getOrDefault(false)
    }

    fun setLocked(file: Path, locked: Boolean): Boolean {
        val checked = requireManagedReplay(file)
        val meta = requireHealthyRetentionMetadata()
        val key = lockKey(checked)
        val changed = if (locked) meta.locked.add(key) else meta.locked.remove(key)
        if (changed) writeRetentionMetadata(meta.locked, meta.preserved)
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
        existingSidecarCamPath(file) != null

    internal fun isUserPreserved(file: Path, metadata: RetentionMetadata? = null): Boolean {
        if (isImported(file)) return true
        if (!autoPattern.matches(file.fileName.toString())) return true
        if (hasCamSidecar(file)) return true
        val meta = metadata ?: readRetentionMetadata()
        if (meta.corrupted) return true
        val key = runCatching { lockKey(file) }.getOrNull() ?: return false
        return key in meta.locked || key in meta.preserved
    }

    private fun publishFile(target: Path, write: (Path) -> Unit): Path =
        ReplayArchiveTransactions.publishFileSafely(
            target = target,
            forceNonAtomic = forceNonAtomicMoveForTest,
            stepHook = transactionStepHookForTest,
            write = write,
        )

    private fun moveAtomically(source: Path, target: Path): Path =
        ReplayArchiveTransactions.moveWithFallback(source, target, forceNonAtomic = forceNonAtomicMoveForTest)

    private fun requireManagedReplay(file: Path): Path {
        val normRoot = root.toAbsolutePath().normalize()
        val norm = file.toAbsolutePath().normalize()
        require(norm.startsWith(normRoot)) { "Replay file outside archive root" }
        require(norm.fileName.toString().endsWith(REPLAY_SUFFIX, ignoreCase = true)) { "Not a replay file" }
        require(Files.isRegularFile(norm, NOFOLLOW_LINKS)) { "Replay file missing" }
        return norm
    }

    internal fun store(profiler: LiveHotspotProfiler, tape: ReplayTape?): Path? {
        if (tape == null) {
            profiler.writeManagedSummary(diagnostics.resolve("unpaired"))
            return null
        }
        Files.createDirectories(root)
        Files.createDirectories(diagnostics)
        var key: String
        var target: Path
        var ledger: Path
        do {
            key = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
            target = root.resolve("$key$REPLAY_SUFFIX")
            ledger = diagnostics.resolve("$key$SUMMARY_SUFFIX")
        } while (Files.exists(target, NOFOLLOW_LINKS) || Files.exists(ledger, NOFOLLOW_LINKS))
        val scrubbedSummary = profiler.buildSummary().copy(mapId = "local", visualIdentity = null, visualProfile = null)
        profiler.writeSummaryJson(ledger, scrubbedSummary)
        val published = try {
            publishMainOnly(ledger, tape)
        } catch (failure: Exception) {
            runCatching { Files.deleteIfExists(ledger) }
            throw failure
        }
        evictAutoPoolOverflow(protectedFile = published)
        return published
    }

    internal fun storeDirect(tape: ReplayTape): Path {
        Files.createDirectories(root)
        var target: Path
        do {
            val key = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
            target = root.resolve("$key$REPLAY_SUFFIX")
        } while (Files.exists(target, NOFOLLOW_LINKS))
        publishFile(target) { Files.write(it, tape.encode()) }
        evictAutoPoolOverflow(protectedFile = target)
        return target
    }

    private fun publishMainOnly(ledger: Path, tape: ReplayTape): Path {
        val key = ledger.fileName.toString().removeSuffix(SUMMARY_SUFFIX)
        val target = root.resolve("$key$REPLAY_SUFFIX")
        require(autoPattern.matches(target.fileName.toString()) && summary(target) == ledger)
        require(!Files.exists(target, NOFOLLOW_LINKS)) { "Refusing to overwrite existing replay '$target'" }
        publishFile(target) { Files.write(it, tape.encode()) }
        return target
    }

    private fun evictAutoPoolOverflow(protectedFile: Path) {
        lastEvictionFailureForTest = null
        val meta = readRetentionMetadata()
        if (meta.corrupted) {
            // Freeze rolling eviction whenever lock/retention metadata is unreadable or corrupt.
            return
        }
        val keepOthers = (autoRetentionLimit - 1).coerceAtLeast(0)
        val candidates = history()
            .filter { it != protectedFile && !isUserPreserved(it, meta) }
            .drop(keepOthers)
        for (old in candidates) {
            if (readRetentionMetadata().corrupted) break
            val oldSum = summary(old)
            val res = runCatching {
                ReplayArchiveTransactions.evictSingleAutoEntry(
                    replayFile = old,
                    summaryFile = oldSum,
                    forceNonAtomic = forceNonAtomicMoveForTest,
                    stepHook = transactionStepHookForTest,
                )
            }
            if (res.isFailure) {
                lastEvictionFailureForTest = res.exceptionOrNull()
                if (readRetentionMetadata().corrupted) break
            }
        }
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
     * never decodes full frame streams or embedded keyframes). Non-empty malformed `launch` blobs
     * are flagged as [ReplayCompatibilityStatus.CORRUPTED] while legal empty `launch` entries stay
     * compatible.
     */
    fun scanEntries(
        expectedEngineVersion: String,
        expectedContentHash: String?,
        mapAvailable: (ReplayHeader) -> Boolean,
    ): List<ReplayListEntry> {
        val meta = readRetentionMetadata()
        val files = allReplayFiles()
        val entries = ArrayList<ReplayListEntry>(files.size)
        for (file in files) {
            val mtime = runCatching { Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis() }.getOrDefault(0L)
            val size = runCatching { Files.size(file) }.getOrDefault(0L)
            val imported = isImported(file)
            val autoNamed = isAutoNamed(file)
            val key = runCatching { lockKey(file) }.getOrNull()
            val locked = !meta.corrupted && key != null && key in meta.locked
            val explicitlyRenamed = !meta.corrupted && key != null && key in meta.preserved
            val hasCam = hasCamSidecar(file)
            val preserved = imported || !autoNamed || locked || hasCam || explicitlyRenamed || meta.corrupted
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
                        mapDisplayName = null,
                    ),
                )
                continue
            }

            var launchCorrupt = false
            val launchSummary: ReplayLaunchSummary? = if (!header.hasLaunch) {
                null
            } else {
                val parsedResult = runCatching {
                    val summary = header.readLaunch { readLaunchSummary() }
                        ?: throw IllegalArgumentException("Unexpected empty launch summary")
                    require(header.identity.mapId != "pack" && summary.mapId == header.identity.mapId) {
                        "Replay launch mapId '${summary.mapId}' mismatches header '${header.identity.mapId}'"
                    }
                    require(summary.randomSeed == header.seed) { "Replay launch seed mismatch" }
                    summary
                }
                if (parsedResult.isFailure) {
                    launchCorrupt = true
                    null
                } else {
                    parsedResult.getOrNull()
                }
            }

            val mapTitle = launchSummary?.mapDisplayName?.takeIf { it.isNotBlank() } ?: header.identity.mapId
            val displayName = if (autoNamed && !explicitlyRenamed) mapTitle else stem
            val status = when {
                launchCorrupt -> ReplayCompatibilityStatus.CORRUPTED
                header.identity.engineVersion != expectedEngineVersion -> ReplayCompatibilityStatus.ENGINE_VERSION_MISMATCH
                expectedContentHash != null && header.identity.contentHash != expectedContentHash -> ReplayCompatibilityStatus.CONTENT_PACK_MISMATCH
                !header.hasEmbeddedMap && !mapAvailable(header) -> ReplayCompatibilityStatus.MAP_MISSING
                else -> ReplayCompatibilityStatus.COMPATIBLE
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
                    mapDisplayName = mapTitle,
                ),
            )
        }
        return entries
    }

    /**
     * Atomically renames `<old>.rwrereplay` together with any companion `<old>.cam.json`, paired
     * slot-isolated hotspot summary, and retention metadata via same-volume staging and full
     * rollback on partial failure, permanently recording user-preserved identity.
     */
    fun rename(file: Path, newDisplayName: String): Path {
        val source = requireManagedReplay(file)
        val meta = requireHealthyRetentionMetadata()
        val stem = sanitizeReplayStem(newDisplayName)
        val targetName = "$stem$REPLAY_SUFFIX"
        val target = source.resolveSibling(targetName)
        val sourceName = source.fileName.toString()
        if (sourceName == targetName) {
            val key = lockKey(source)
            if (meta.preserved.add(key)) {
                writeRetentionMetadata(meta.locked, meta.preserved)
            }
            return source
        }

        val existingOldCam = existingSidecarCamPath(source)
        val oldCam = existingOldCam ?: sidecarCamPath(source)
        val newCam = sidecarCamPath(target)
        val newCamName = newCam.fileName.toString()
        val hadCam = existingOldCam != null

        // Case-fold collision & orphan sidecar precheck in the parent archive directory
        fun isSameExistingFile(a: Path, b: Path): Boolean =
            a.fileName.toString() == b.fileName.toString() || runCatching { Files.isSameFile(a, b) }.getOrDefault(false)

        if (Files.isDirectory(source.parent, NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(source.parent).use { siblings ->
                for (sib in siblings) {
                    val sibName = sib.fileName.toString()
                    if (isSameExistingFile(sib, source) || (hadCam && isSameExistingFile(sib, oldCam))) continue
                    require(!sibName.equals(targetName, ignoreCase = true)) {
                        "A replay named '$stem' already exists"
                    }
                    require(!sibName.equals(newCamName, ignoreCase = true)) {
                        "Target .cam.json sidecar already exists"
                    }
                }
            }
        }

        val oldSummary = summary(source)
        val newSummary = summary(target)
        val newSummaryName = newSummary.fileName.toString()
        val hadSummary = Files.isRegularFile(oldSummary, NOFOLLOW_LINKS)
        if (newSummary.parent != null && Files.isDirectory(newSummary.parent, NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(newSummary.parent).use { sumSibs ->
                for (sib in sumSibs) {
                    val sibName = sib.fileName.toString()
                    if (hadSummary && newSummary.parent == oldSummary.parent && isSameExistingFile(sib, oldSummary)) continue
                    require(!sibName.equals(newSummaryName, ignoreCase = true)) {
                        "Target diagnostic summary already exists"
                    }
                }
            }
        }

        val oldKey = lockKey(source)
        val newKey = lockKey(target)
        val nextLocked = LinkedHashSet(meta.locked).apply {
            if (remove(oldKey)) add(newKey)
        }
        val nextPreserved = LinkedHashSet(meta.preserved).apply {
            remove(oldKey)
            add(newKey)
        }
        val nextLocksBytes = encodeRetentionMetadataBytes(nextLocked, nextPreserved)

        val txnId = UUID.randomUUID().toString()
        val stagedMain = source.resolveSibling(".txn-$txnId-main.tmp")
        val stagedCam = oldCam.resolveSibling(".txn-$txnId-cam.tmp")
        val stagedSum = oldSummary.resolveSibling(".txn-$txnId-sum.tmp")
        val hadLocksFile = Files.isRegularFile(locksFile, NOFOLLOW_LINKS)
        val stagedOldLocks = locksFile.resolveSibling(".txn-$txnId-oldlocks.tmp")
        val stagedNewLocks = locksFile.resolveSibling(".txn-$txnId-newlocks.tmp")

        var mainLoc: Path = source
        var camLoc: Path? = if (hadCam) oldCam else null
        var sumLoc: Path? = if (hadSummary) oldSummary else null
        var pendingMarker: Path? = null
        var locksBackedUp = false
        var locksCommitted = false

        try {
            if (nextLocksBytes != null) {
                Files.createDirectories(locksFile.parent)
                Files.write(stagedNewLocks, nextLocksBytes)
            }
            pendingMarker = ReplayArchiveTransactions.writePendingMarker(root, txnId, "rename", source.toString())

            invokeStepHook("RENAME_STAGE_MAIN")
            moveAtomically(source, stagedMain)
            mainLoc = stagedMain

            if (hadCam) {
                invokeStepHook("RENAME_STAGE_CAM")
                moveAtomically(oldCam, stagedCam)
                camLoc = stagedCam
            }
            if (hadSummary) {
                invokeStepHook("RENAME_STAGE_SUMMARY")
                moveAtomically(oldSummary, stagedSum)
                sumLoc = stagedSum
            }

            invokeStepHook("RENAME_COMMIT_MAIN")
            moveAtomically(stagedMain, target)
            mainLoc = target

            if (hadCam) {
                invokeStepHook("RENAME_COMMIT_CAM")
                moveAtomically(stagedCam, newCam)
                camLoc = newCam
            }
            if (hadSummary) {
                Files.createDirectories(newSummary.parent)
                invokeStepHook("RENAME_COMMIT_SUMMARY")
                moveAtomically(stagedSum, newSummary)
                sumLoc = newSummary
            }

            invokeStepHook("RENAME_COMMIT_LOCKS")
            if (hadLocksFile) {
                moveAtomically(locksFile, stagedOldLocks)
                locksBackedUp = true
            }
            if (nextLocksBytes != null) {
                moveAtomically(stagedNewLocks, locksFile)
            }
            locksCommitted = true
            ReplayArchiveTransactions.clearPendingMarker(pendingMarker)
            runCatching { Files.deleteIfExists(stagedOldLocks) }
            runCatching { Files.deleteIfExists(stagedNewLocks) }
            return target
        } catch (failure: Exception) {
            val unrecovered = LinkedHashMap<String, String>()
            if (locksBackedUp) {
                runCatching {
                    invokeStepHook("RENAME_ROLLBACK_LOCKS")
                    moveAtomically(stagedOldLocks, locksFile)
                }.onSuccess {
                    runCatching { Files.deleteIfExists(stagedNewLocks) }
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[locksFile.toString()] = stagedOldLocks.toString()
                }
            } else {
                if (locksCommitted) {
                    runCatching { Files.deleteIfExists(locksFile) }
                }
                runCatching { Files.deleteIfExists(stagedNewLocks) }
            }
            if (sumLoc != null && sumLoc != oldSummary) {
                runCatching {
                    invokeStepHook("RENAME_ROLLBACK_SUMMARY")
                    moveAtomically(sumLoc, oldSummary)
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[oldSummary.toString()] = sumLoc.toString()
                }
            }
            if (camLoc != null && camLoc != oldCam) {
                runCatching {
                    invokeStepHook("RENAME_ROLLBACK_CAM")
                    moveAtomically(camLoc, oldCam)
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[oldCam.toString()] = camLoc.toString()
                }
            }
            if (mainLoc != source) {
                runCatching {
                    invokeStepHook("RENAME_ROLLBACK_MAIN")
                    moveAtomically(mainLoc, source)
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[source.toString()] = mainLoc.toString()
                }
            }
            if (unrecovered.isNotEmpty()) {
                ReplayArchiveTransactions.writeRecoveryManifest(root, txnId, "rename", unrecovered, failure)
            } else {
                ReplayArchiveTransactions.clearPendingMarker(pendingMarker)
            }
            throw failure
        }
    }

    /**
     * Atomically deletes `<name>.rwrereplay` along with any companion `<name>.cam.json` sidecar,
     * slot-isolated hotspot summary, and retention metadata via same-volume staging so partial I/O
     * failures restore all original bytes and lock state cleanly.
     */
    fun delete(file: Path): Boolean {
        val source = requireManagedReplay(file)
        val meta = requireHealthyRetentionMetadata()
        val key = lockKey(source)
        val existingCam = existingSidecarCamPath(source)
        val cam = existingCam ?: sidecarCamPath(source)
        val sum = summary(source)
        val hadCam = existingCam != null
        val hadSummary = Files.isRegularFile(sum, NOFOLLOW_LINKS)
        val parent = source.parent
        val wasImported = isImported(source)

        val nextLocked = LinkedHashSet(meta.locked).apply { remove(key) }
        val nextPreserved = LinkedHashSet(meta.preserved).apply { remove(key) }
        val locksChanged = nextLocked.size != meta.locked.size || nextPreserved.size != meta.preserved.size
        val nextLocksBytes = encodeRetentionMetadataBytes(nextLocked, nextPreserved)

        val txnId = UUID.randomUUID().toString()
        val stagedMain = source.resolveSibling(".txn-$txnId-del-main.tmp")
        val stagedCam = cam.resolveSibling(".txn-$txnId-del-cam.tmp")
        val stagedSum = sum.resolveSibling(".txn-$txnId-del-sum.tmp")
        val hadLocksFile = Files.isRegularFile(locksFile, NOFOLLOW_LINKS)
        val stagedOldLocks = locksFile.resolveSibling(".txn-$txnId-del-oldlocks.tmp")
        val stagedNewLocks = locksFile.resolveSibling(".txn-$txnId-del-newlocks.tmp")

        var pendingMarker: Path? = null
        var mainStaged = false
        var camStaged = false
        var sumStaged = false
        var locksBackedUp = false
        var locksCommitted = false

        try {
            if (locksChanged && nextLocksBytes != null) {
                Files.createDirectories(locksFile.parent)
                Files.write(stagedNewLocks, nextLocksBytes)
            }
            pendingMarker = ReplayArchiveTransactions.writePendingMarker(root, txnId, "delete", source.toString())

            invokeStepHook("DELETE_STAGE_MAIN")
            moveAtomically(source, stagedMain)
            mainStaged = true

            if (hadCam) {
                invokeStepHook("DELETE_STAGE_CAM")
                moveAtomically(cam, stagedCam)
                camStaged = true
            }
            if (hadSummary) {
                invokeStepHook("DELETE_STAGE_SUMMARY")
                moveAtomically(sum, stagedSum)
                sumStaged = true
            }

            invokeStepHook("DELETE_COMMIT_LOCKS")
            if (locksChanged) {
                if (hadLocksFile) {
                    moveAtomically(locksFile, stagedOldLocks)
                    locksBackedUp = true
                }
                if (nextLocksBytes != null) {
                    moveAtomically(stagedNewLocks, locksFile)
                }
                locksCommitted = true
            }
        } catch (failure: Exception) {
            val unrecovered = LinkedHashMap<String, String>()
            if (locksBackedUp) {
                runCatching {
                    invokeStepHook("DELETE_ROLLBACK_LOCKS")
                    moveAtomically(stagedOldLocks, locksFile)
                }.onSuccess {
                    runCatching { Files.deleteIfExists(stagedNewLocks) }
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[locksFile.toString()] = stagedOldLocks.toString()
                }
            } else {
                if (locksCommitted) {
                    runCatching { Files.deleteIfExists(locksFile) }
                }
                runCatching { Files.deleteIfExists(stagedNewLocks) }
            }
            if (sumStaged) {
                runCatching {
                    invokeStepHook("DELETE_ROLLBACK_SUMMARY")
                    moveAtomically(stagedSum, sum)
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[sum.toString()] = stagedSum.toString()
                }
            }
            if (camStaged) {
                runCatching {
                    invokeStepHook("DELETE_ROLLBACK_CAM")
                    moveAtomically(stagedCam, cam)
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[cam.toString()] = stagedCam.toString()
                }
            }
            if (mainStaged) {
                runCatching {
                    invokeStepHook("DELETE_ROLLBACK_MAIN")
                    moveAtomically(stagedMain, source)
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[source.toString()] = stagedMain.toString()
                }
            }
            if (unrecovered.isNotEmpty()) {
                ReplayArchiveTransactions.writeRecoveryManifest(root, txnId, "delete", unrecovered, failure)
            } else {
                ReplayArchiveTransactions.clearPendingMarker(pendingMarker)
            }
            throw failure
        }

        // Commit point reached: purge staged files, pending marker & empty slot directories
        ReplayArchiveTransactions.clearPendingMarker(pendingMarker)
        runCatching { Files.deleteIfExists(stagedMain) }
        runCatching { Files.deleteIfExists(stagedCam) }
        runCatching { Files.deleteIfExists(stagedSum) }
        runCatching { Files.deleteIfExists(stagedOldLocks) }
        runCatching { Files.deleteIfExists(stagedNewLocks) }

        if (wasImported) {
            if (parent != null && Files.isDirectory(parent, NOFOLLOW_LINKS)) {
                val isEmpty = Files.newDirectoryStream(parent).use { it.none() }
                if (isEmpty) runCatching { Files.deleteIfExists(parent) }
            }
            val sumParent = sum.parent
            if (sumParent != null && Files.isDirectory(sumParent, NOFOLLOW_LINKS)) {
                val sumEmpty = Files.newDirectoryStream(sumParent).use { it.none() }
                if (sumEmpty) runCatching { Files.deleteIfExists(sumParent) }
            }
        }
        return true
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
     * the companion `.rwrereplay` binary file.
     */
    fun exportCamSidecar(replayFile: Path, targetDir: Path = exportsDir): Path? {
        val source = requireManagedReplay(replayFile)
        val cam = existingSidecarCamPath(source) ?: return null
        Files.createDirectories(targetDir)
        val destination = targetDir.resolve(sidecarCamPath(source).fileName.toString())
        return publishFile(destination) { tmp ->
            Files.copy(cam, tmp, REPLACE_EXISTING)
        }
    }

    /**
     * Validates non-emptiness, replay identity, step bounds, and sub-world set, then atomically
     * installs a `.cam.json` director sidecar paired with [replayFile].
     */
    fun importCamSidecar(replayFile: Path, rawJson: String): Path {
        val source = requireManagedReplay(replayFile)
        requireHealthyRetentionMetadata()
        val parsed = ReplayDirectorTrack.decodeJson(rawJson)
        require(!parsed.isEmpty) { "Sidecar .cam.json contains no keyframes" }
        parsed.validateAgainstReplay(source)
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
        private const val IMPORTED_SUMMARY_SLOTS_DIR: String = "imported-slots"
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

        internal fun findCompanionCamSidecarInDirectory(parent: Path, expectedStem: String): Path? {
            if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) return null
            val expectedLen = expectedStem.length + CAM_SIDECAR_SUFFIX.length
            Files.newDirectoryStream(parent).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    if (name.length == expectedLen &&
                        name.startsWith(expectedStem) &&
                        name.endsWith(CAM_SIDECAR_SUFFIX, ignoreCase = true) &&
                        Files.isRegularFile(entry, NOFOLLOW_LINKS)
                    ) {
                        return entry
                    }
                }
            }
            return null
        }

        fun existingSidecarCamPath(replayFile: Path): Path? {
            val canonical = sidecarCamPath(replayFile)
            if (Files.isRegularFile(canonical, NOFOLLOW_LINKS)) return canonical
            val parent = replayFile.parent ?: return null
            val expectedStem = stripReplaySuffix(replayFile.fileName.toString())
            return findCompanionCamSidecarInDirectory(parent, expectedStem)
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
