package com.rustedwarfare.reforge.client.outgame

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.Semaphore

/**
 * A page owns one decoder and one GL cache. Only the decoder invokes load. CPU buffers
 * are handed over exactly once, including when a non-interruptible decode outlives the page.
 * request / pump / lookup / close are confined to the render thread.
 */
internal class PickerStream<K : Any, C : Any, T : Any>(
    private val capacity: Int,
    private val load: (K) -> C,
    private val discard: (C) -> Unit,
    private val upload: (C) -> T,
    private val release: (T) -> Unit,
) : AutoCloseable {
    private val textures = LinkedHashMap<K, T>(capacity, 0.75f, true)
    private val pending = HashSet<K>()
    private val failed = HashSet<K>()
    private val jobs = LinkedBlockingDeque<K>()
    private val buffers = Semaphore(3)
    private val ready = java.util.ArrayDeque<Pair<K, C?>>()
    @Volatile private var closed = false
    var uploads = 0
        private set
    private val decoder = Thread({ decode() }, "map-preview").apply {
        isDaemon = true
        start()
    }

    operator fun get(key: K): T? = textures[key]

    fun request(key: K, visible: Boolean = false) {
        if (closed || key in textures || key in failed) return
        if (pending.add(key)) {
            if (visible) jobs.addFirst(key) else jobs.addLast(key)
        } else if (visible && jobs.remove(key)) {
            jobs.addFirst(key)
        }
    }

    private fun decode() {
        try {
            while (!closed) {
                buffers.acquire()
                val key = jobs.takeFirst()
                if (closed) break
                val data = try {
                    load(key)
                } catch (_: Exception) {
                    // A missing or invalid map keeps its label and placeholder for this visit.
                    null
                }
                synchronized(ready) {
                    if (closed) data?.let(discard) else ready.addLast(key to data)
                }
            }
        } catch (_: InterruptedException) {
            // Page closed while waiting for a job or a buffer.
        }
    }

    /** Called once per visible BootstrapScreen render, never from the draw traversal. */
    fun pump() {
        val (key, data) = synchronized(ready) { ready.pollFirst() } ?: return
        buffers.release()
        pending.remove(key)
        if (data == null) {
            failed.add(key)
            return
        }
        val texture = try {
            upload(data)
        } finally {
            discard(data)
        }
        textures[key] = texture
        uploads++
        if (textures.size > capacity) {
            val oldest = textures.entries.iterator()
            val evicted = oldest.next().value
            oldest.remove()
            release(evicted)
        }
    }

    override fun close() {
        if (closed) return
        synchronized(ready) {
            closed = true
            while (ready.isNotEmpty()) ready.removeFirst().second?.let(discard)
        }
        decoder.interrupt()
        jobs.clear()
        pending.clear()
        textures.values.forEach(release)
        textures.clear()
    }
}
