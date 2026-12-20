package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.diagnostics.preserveFailure

internal enum class ActivationResult { ACTIVE, STALE }

/** install is a host-thread reference swap only. Callbacks and I/O run after transfer. */
internal class Activation(val install: () -> Unit, val retire: () -> Unit, val announce: () -> Unit)

internal class PreparedMatch private constructor(val request: SandboxLoad) : AutoCloseable {
    private val owned = ArrayDeque<AutoCloseable>()
    private var activation: Activation? = null

    class Preparation internal constructor(private val target: PreparedMatch) {
        fun <T : AutoCloseable> own(resource: T): T = resource.also { target.owned.addFirst(it) }
    }

    companion object {
        fun prepare(request: SandboxLoad, build: Preparation.() -> Activation): PreparedMatch {
            val candidate = PreparedMatch(request)
            try {
                candidate.activation = Preparation(candidate).build()
                return candidate
            } catch (failure: Throwable) {
                preserveFailure(failure) { candidate.close() }
                throw failure
            }
        }
    }

    internal fun transfer(): Activation {
        val next = checkNotNull(activation)
        activation = null
        owned.clear()
        next.install()
        return next
    }

    internal val pending get() = activation != null

    override fun close() {
        activation = null
        var first: Throwable? = null
        while (owned.isNotEmpty()) {
            val resource = owned.removeFirst()
            try {
                resource.close()
            } catch (failure: Throwable) {
                val primary = first
                if (primary == null) first = failure else if (primary !== failure) primary.addSuppressed(failure)
            }
        }
        first?.let { throw it }
    }
}
