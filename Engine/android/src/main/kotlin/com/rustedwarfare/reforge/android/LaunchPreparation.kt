package com.rustedwarfare.reforge.android

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.locks.ReentrantLock

/** Each Activity owns one mailbox. Serialization of writes across Activity generations is worker-only. */
internal class LaunchPreparation<T>(
    prepare: () -> T,
    private val release: (T) -> Unit,
) : AutoCloseable {
    private var cancelled = false
    private var ready: Result<T>? = null
    private val worker = Thread({
        val result = runCatching {
            installation.lockInterruptibly()
            try {
                checkLaunch()
                prepare()
            } finally {
                installation.unlock()
            }
        }
        val stale = synchronized(this) {
            if (!cancelled) ready = result
            cancelled
        }
        if (stale) result.onSuccess(release)
    }, "prepare-launch").apply { isDaemon = true; start() }

    @Synchronized fun poll(): Result<T>? = ready.also { ready = null }

    override fun close() {
        val pending = synchronized(this) {
            cancelled = true
            poll()
        }
        worker.interrupt()
        pending?.onSuccess(release)
    }

    companion object {
        private val installation = ReentrantLock()
    }
}

internal fun checkLaunch() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Launch cancelled")
}

internal fun publishStamp(path: Path, digest: String) {
    checkLaunch()
    val temp = Files.createTempFile(path.parent, ".stamp-", ".tmp")
    try {
        Files.write(temp, (digest + "\n").toByteArray())
        checkLaunch()
        Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}
