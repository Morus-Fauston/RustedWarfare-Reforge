package com.rustedwarfare.reforge.core.sim.checkpoint

import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

data class SaveSlotSummary(
    val slotId: String,
    val header: SaveSlotHeader?,
    val status: SaveCompatibilityStatus?,
    val backupFallbackAvailable: Boolean = false,
) {
    val empty get() = status == null
}

data class SaveLoadResult<T>(
    val status: SaveCompatibilityStatus,
    val header: SaveSlotHeader? = null,
    val value: T? = null,
    val recoveredFromBackup: Boolean = false,
) {
    val stepIndex get() = header?.stepIndex
}

class MatchSaveRepository internal constructor(
    private val directory: Path,
    private val publish: (Path, Path) -> Unit,
) {
    constructor(directory: Path) : this(directory, ::replaceFile)

    companion object {
        const val AUTO = "autosave"
        const val QUICK = "slot-1"
        val slots: List<String> = java.util.Collections.unmodifiableList(listOf(AUTO) + (1..8).map { "slot-$it" })
        private val monitor = Any()
    }

    private fun file(slot: String, suffix: String = ""): Path {
        require(slot in slots)
        return directory.resolve("$slot.sav$suffix")
    }

    fun save(header: SaveSlotHeader, write: CheckpointWriter.() -> Unit) {
        require(header.slotId != AUTO)
        commit(header, write)
    }

    fun autosave(header: SaveSlotHeader, write: CheckpointWriter.() -> Unit) {
        require(header.slotId == AUTO)
        commit(header, write)
    }

    // File locks coordinate cooperating clients in separate processes. A JVM monitor
    // also serializes independent repository instances on the same VM.
    private fun exclusive(block: () -> Unit) = synchronized(monitor) {
        Files.createDirectories(directory)
        FileChannel.open(directory.resolve("saves.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use { block() }
        }
    }

    private fun commit(header: SaveSlotHeader, write: CheckpointWriter.() -> Unit) = exclusive {
        val slot = header.slotId
        val tmp = file(slot, ".tmp")
        val main = file(slot)
        Files.deleteIfExists(tmp)
        try {
            FileChannel.open(tmp, WRITE, CREATE_NEW).use { SaveEnvelope.write(it, header, write) }
            require(SaveEnvelope.verify(tmp, slot, retainPayload = false).first == header)
            if (valid(main, slot)) rotate(slot, tmp, main) else publish(tmp, main)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun valid(path: Path, slot: String): Boolean = try {
        SaveEnvelope.verify(path, slot, retainPayload = false)
        true
    } catch (_: java.nio.file.NoSuchFileException) {
        false
    } catch (_: java.io.EOFException) {
        false
    } catch (_: java.nio.charset.CharacterCodingException) {
        false
    } catch (failure: java.io.IOException) {
        throw failure
    } catch (_: SaveEnvelope.UnsupportedFormat) {
        false
    } catch (_: RuntimeException) {
        false
    }

    private fun rotate(slot: String, tmp: Path, main: Path) {
        val backup = file(slot, ".bak")
        val previous = file(slot, ".bak.previous")
        val hadBackup = !Files.notExists(backup)
        if (hadBackup) replaceFile(backup, previous)
        try {
            replaceFile(main, backup)
            try {
                publish(tmp, main)
            } catch (failure: Exception) {
                replaceFile(backup, main)
                throw failure
            }
        } catch (failure: Exception) {
            // If rollback itself failed, preserve the last good main in the backup.
            if (hadBackup && Files.notExists(backup)) replaceFile(previous, backup)
            throw failure
        }
        Files.deleteIfExists(previous)
    }

    fun delete(slot: String) {
        val main = file(slot)
        exclusive {
            Files.deleteIfExists(file(slot, ".tmp"))
            Files.deleteIfExists(file(slot, ".bak.previous"))
            Files.deleteIfExists(file(slot, ".bak"))
            Files.deleteIfExists(main)
        }
    }

    fun scan(rules: SaveRequirements): List<SaveSlotSummary> = synchronized(monitor) {
        slots.map { slot ->
            val main = file(slot)
            val backup = file(slot, ".bak")
            inspect(slot, main, rules, false) ?: inspect(slot, backup, rules, true)
                ?: if (Files.notExists(main) && Files.notExists(backup)) SaveSlotSummary(slot, null, null)
                else SaveSlotSummary(slot, null, SaveCompatibilityStatus.CORRUPTED)
        }
    }

    private fun inspect(slot: String, path: Path, rules: SaveRequirements, backup: Boolean): SaveSlotSummary? {
        val header = try {
            SaveEnvelope.scan(path, slot)
        } catch (_: SaveEnvelope.UnsupportedFormat) {
            return SaveSlotSummary(slot, null, SaveCompatibilityStatus.ENGINE_VERSION_MISMATCH)
        } catch (_: Exception) {
            return null
        }
        return SaveSlotSummary(slot, header, rules.status(header), backup)
    }

    fun <T : Any> load(slot: String, rules: SaveRequirements, read: CheckpointReader.() -> T): SaveLoadResult<T> =
        synchronized(monitor) {
            restore(slot, file(slot), rules, false, read)
                ?: restore(slot, file(slot, ".bak"), rules, true, read)
                ?: SaveLoadResult(SaveCompatibilityStatus.CORRUPTED)
        }

    private fun <T : Any> restore(
        slot: String, path: Path, rules: SaveRequirements, backup: Boolean, read: CheckpointReader.() -> T,
    ): SaveLoadResult<T>? {
        val (header, payload) = try {
            SaveEnvelope.verify(path, slot, retainPayload = true)
        } catch (_: SaveEnvelope.UnsupportedFormat) {
            return SaveLoadResult(SaveCompatibilityStatus.ENGINE_VERSION_MISMATCH)
        } catch (_: Exception) {
            return null
        }
        val status = rules.status(header)
        if (status != SaveCompatibilityStatus.COMPATIBLE) return SaveLoadResult(status, header)
        return try {
            SaveLoadResult(status, header, SaveEnvelope.decode(checkNotNull(payload), read), backup)
        } catch (_: Exception) {
            null
        }
    }
}

private fun replaceFile(from: Path, to: Path) {
    try {
        Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(from, to, REPLACE_EXISTING)
    }
}
