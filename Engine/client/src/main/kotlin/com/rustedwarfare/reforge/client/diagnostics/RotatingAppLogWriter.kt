package com.rustedwarfare.reforge.client.diagnostics

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Only the worker touches files. If the producer outruns it, count dropped messages instead of blocking GL. */
internal class RotatingAppLogWriter(root: Path, private val today: () -> LocalDate = { LocalDate.now() }) : AutoCloseable {
    val directory = root.toAbsolutePath().normalize().resolve("logs")
    private class FlushBarrier : Runnable {
        val done = CountDownLatch(1)
        override fun run() = done.countDown()
    }

    private val dropped = AtomicInteger()
    private val worker = ThreadPoolExecutor(
        1, 1, 15L, TimeUnit.SECONDS, ArrayBlockingQueue(128),
        java.util.concurrent.ThreadFactory { job -> Thread(job, "app-log").apply { isDaemon = true } },
        java.util.concurrent.RejectedExecutionHandler { task, _ ->
            if (task is FlushBarrier) task.run() else dropped.incrementAndGet()
        },
    ).apply { allowCoreThreadTimeOut(true) }
    private var current: LocalDate? = null
    @Volatile private var full: LocalDate? = null
    @Volatile private var recent = ""

    fun record(event: String, error: Throwable? = null) {
        val date = today()
        if (worker.isShutdown || full == date) return
        val time = LocalTime.now().withNano(0)
        worker.execute {
            runCatching {
                val lost = dropped.getAndSet(0)
                val body = buildString {
                    if (lost > 0) append("dropped=$lost ")
                    append(time).append(' ').append(event.take(4096))
                    if (error != null) {
                        append(' ').append(error.javaClass.name).append(' ').append(error.message?.take(1024))
                        error.stackTrace.take(32).forEach { append("\n  at ").append(it) }
                    }
                }
                val line = redact(body).take(16384) + "\n"
                recent = (recent + line).takeLast(3072)
                append(date, line.toByteArray())
            }
        }
    }

    fun tail(): String = recent.trimEnd()

    fun flush() {
        if (worker.isShutdown) return
        val barrier = FlushBarrier()
        worker.execute(barrier)
        barrier.done.await(2, TimeUnit.SECONDS)
    }

    override fun close() {
        worker.shutdown()
        worker.awaitTermination(2, TimeUnit.SECONDS)
    }

    private fun append(date: LocalDate, bytes: ByteArray) {
        if (full == date) return
        Files.createDirectories(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        if (current != date) {
            Files.newDirectoryStream(directory, "reforge-*.log").use { files ->
                for (file in files) {
                    val stamp = LOG_NAME.matchEntire(file.fileName.toString())?.groupValues?.get(1) ?: continue
                    val old = runCatching { LocalDate.parse(stamp) }.getOrNull() ?: continue
                    if (old < date.minusDays(6) && file.parent == directory && Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                        runCatching { Files.deleteIfExists(file) }
                    }
                }
            }
            current = date
            full = null
        }
        val path = directory.resolve("reforge-$date.log")
        FileChannel.open(path, CREATE, READ, WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use {
                val size = channel.size()
                if (size >= LIMIT || hasMarker(channel, size)) {
                    full = date
                    return
                }
                val payload = if (size + bytes.size + MARKER.size > LIMIT) MARKER else bytes
                if (size + payload.size <= LIMIT) {
                    channel.position(size)
                    val data = ByteBuffer.wrap(payload)
                    while (data.hasRemaining()) channel.write(data)
                }
                if (payload === MARKER) full = date
            }
        }
    }

    private fun hasMarker(channel: FileChannel, size: Long): Boolean {
        if (size < MARKER.size) return false
        val data = ByteBuffer.allocate(MARKER.size)
        channel.position(size - MARKER.size)
        while (data.hasRemaining()) if (channel.read(data) <= 0) return false
        return data.array().contentEquals(MARKER)
    }

    companion object {
        private const val LIMIT = 16L * 1024 * 1024
        private val MARKER = "[daily log truncated]\n".toByteArray()
        private val LOG_NAME = Regex("""reforge-(\d{4}-\d{2}-\d{2})\.log""")
        private val HOME = Regex("""(?i)(?:[a-z]:)?[/\\](?:users|home)[/\\][^/\\\s]+""")
        fun redact(text: String): String {
            val home = System.getProperty("user.home").orEmpty()
            val safe = if (home.length <= 1) text else text.replace(home, "~", ignoreCase = true)
                .replace(home.replace('\\', '/'), "~", ignoreCase = true)
            return HOME.replace(safe, "~")
        }
    }
}
