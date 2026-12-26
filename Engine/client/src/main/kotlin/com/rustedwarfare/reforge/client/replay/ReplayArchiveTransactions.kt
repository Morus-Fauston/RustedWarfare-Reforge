package com.rustedwarfare.reforge.client.replay

import org.hjson.JsonObject
import org.hjson.Stringify
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/**
 * Same-volume multi-file transaction helpers for [ReplayArchive] ensuring:
 * - Atomic move with graceful fallback when `ATOMIC_MOVE` is unsupported by the filesystem;
 * - Safe overwrite publication that backs up any pre-existing target file before non-atomic replacement;
 * - Surviving-backup preservation + `.txn-<id>-recovery.json` manifest whenever a rollback move
 *   encounters a secondary I/O failure, never deleting the last surviving copy in `finally`.
 */
internal object ReplayArchiveTransactions {
    fun moveWithFallback(
        source: Path,
        target: Path,
        forceNonAtomic: Boolean = false,
    ): Path {
        if (forceNonAtomic) {
            return Files.move(source, target, REPLACE_EXISTING)
        }
        return try {
            Files.move(source, target, REPLACE_EXISTING, ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, REPLACE_EXISTING)
        }
    }

    fun publishFileSafely(
        target: Path,
        forceNonAtomic: Boolean = false,
        stepHook: ((String) -> Unit)? = null,
        write: (Path) -> Unit,
    ): Path {
        Files.createDirectories(target.parent)
        val txnId = UUID.randomUUID().toString()
        val tmp = target.resolveSibling(".pending-$txnId.tmp")
        val hadExisting = Files.isRegularFile(target, NOFOLLOW_LINKS)
        val existingBackup = target.resolveSibling(".bak-$txnId.tmp")
        var backedUpExisting = false
        var published = false
        try {
            write(tmp)
            val out = if (!forceNonAtomic) {
                try {
                    stepHook?.invoke("PUBLISH_COMMIT_TARGET")
                    Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    if (hadExisting) {
                        stepHook?.invoke("PUBLISH_BACKUP_EXISTING")
                        Files.move(target, existingBackup, REPLACE_EXISTING)
                        backedUpExisting = true
                    }
                    stepHook?.invoke("PUBLISH_COMMIT_TARGET_FALLBACK")
                    Files.move(tmp, target, REPLACE_EXISTING)
                }
            } else {
                if (hadExisting) {
                    stepHook?.invoke("PUBLISH_BACKUP_EXISTING")
                    Files.move(target, existingBackup, REPLACE_EXISTING)
                    backedUpExisting = true
                }
                stepHook?.invoke("PUBLISH_COMMIT_TARGET")
                Files.move(tmp, target, REPLACE_EXISTING)
            }
            published = true
            if (backedUpExisting) {
                runCatching { Files.deleteIfExists(existingBackup) }
            }
            return out
        } catch (failure: Exception) {
            if (!published) {
                if (backedUpExisting && !Files.exists(target, NOFOLLOW_LINKS)) {
                    val restoreRes = runCatching {
                        stepHook?.invoke("PUBLISH_RESTORE_EXISTING")
                        moveWithFallback(existingBackup, target, forceNonAtomic = forceNonAtomic)
                    }
                    if (restoreRes.isFailure) {
                        failure.addSuppressed(restoreRes.exceptionOrNull()!!)
                        writeRecoveryManifest(
                            dir = target.parent,
                            txnId = txnId,
                            operation = "publish",
                            unrecovered = mapOf(target.toString() to existingBackup.toString()),
                        )
                    }
                }
                if (Files.exists(target, NOFOLLOW_LINKS) || !backedUpExisting) {
                    runCatching { Files.deleteIfExists(tmp) }
                }
            }
            throw failure
        }
    }

    fun evictSingleAutoEntry(
        replayFile: Path,
        summaryFile: Path,
        forceNonAtomic: Boolean,
        stepHook: ((String) -> Unit)?,
    ) {
        val txnId = UUID.randomUUID().toString()
        val stagedMain = replayFile.resolveSibling(".txn-$txnId-evict-main.tmp")
        val stagedSum = summaryFile.resolveSibling(".txn-$txnId-evict-sum.tmp")
        val hadMain = Files.exists(replayFile, NOFOLLOW_LINKS)
        val hadSummary = Files.exists(summaryFile, NOFOLLOW_LINKS)
        var mainStaged = false
        var sumStaged = false
        try {
            if (hadMain) {
                if (!Files.isRegularFile(replayFile, NOFOLLOW_LINKS)) {
                    throw IOException("Refusing to evict non-regular replay path: $replayFile")
                }
                stepHook?.invoke("EVICT_STAGE_MAIN")
                moveWithFallback(replayFile, stagedMain, forceNonAtomic)
                mainStaged = true
            }
            if (hadSummary) {
                if (!Files.isRegularFile(summaryFile, NOFOLLOW_LINKS)) {
                    throw IOException("Refusing to evict non-regular summary path: $summaryFile")
                }
                stepHook?.invoke("EVICT_STAGE_SUMMARY")
                moveWithFallback(summaryFile, stagedSum, forceNonAtomic)
                sumStaged = true
            }
        } catch (failure: Exception) {
            val unrecovered = LinkedHashMap<String, String>()
            if (sumStaged) {
                runCatching {
                    stepHook?.invoke("EVICT_ROLLBACK_SUMMARY")
                    moveWithFallback(stagedSum, summaryFile, forceNonAtomic)
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[summaryFile.toString()] = stagedSum.toString()
                }
            }
            if (mainStaged) {
                runCatching {
                    stepHook?.invoke("EVICT_ROLLBACK_MAIN")
                    moveWithFallback(stagedMain, replayFile, forceNonAtomic)
                }.onFailure { err ->
                    failure.addSuppressed(err)
                    unrecovered[replayFile.toString()] = stagedMain.toString()
                }
            }
            if (unrecovered.isNotEmpty()) {
                writeRecoveryManifest(replayFile.parent, txnId, "evict", unrecovered)
            }
            throw failure
        }
        // Both main and summary successfully staged: safe to purge staged files.
        if (mainStaged) runCatching { Files.deleteIfExists(stagedMain) }
        if (sumStaged) runCatching { Files.deleteIfExists(stagedSum) }
    }

    fun writeRecoveryManifest(
        dir: Path?,
        txnId: String,
        operation: String,
        unrecovered: Map<String, String>,
    ) {
        if (dir == null || unrecovered.isEmpty()) return
        runCatching {
            Files.createDirectories(dir)
            val backupsObj = JsonObject()
            for ((orig, backup) in unrecovered) {
                backupsObj.add(orig, backup)
            }
            val root = JsonObject()
                .add("formatVersion", 1)
                .add("transactionId", txnId)
                .add("operation", operation)
                .add("survivingBackups", backupsObj)
            val manifestPath = dir.resolve(".txn-$txnId-recovery.json")
            Files.write(manifestPath, root.toString(Stringify.FORMATTED).toByteArray(Charsets.UTF_8))
        }
    }
}
