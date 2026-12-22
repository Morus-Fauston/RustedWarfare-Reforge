package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.client.themedActivation
import java.io.IOException
import java.nio.file.Path
import kotlin.test.*

internal fun SandboxLaunchState.complete(candidate: Long): Boolean {
    val load = SandboxLoad(candidate, configuration)
    val prepared = PreparedMatch.prepare(load) { Activation({}, {}, {}) }
    return activate(generation, prepared) == ActivationResult.ACTIVE
}

class MatchActivationTest {
    private val launch = SandboxLaunchState(SandboxConfiguration(Path.of("match"), SandboxOptions()))
    private val events = mutableListOf<String>()
    private var active = "old"

    private fun start(): Long {
        val first = launch.start()
        assertTrue(launch.complete(first.generation))
        return first.generation
    }

    private fun prepare(request: SandboxLoad, fail: String? = null) = PreparedMatch.prepare(request) {
        for (name in listOf("graphics", "session", "sounds")) {
            own(AutoCloseable { events += "close-$name" })
            if (fail == name) throw IOException(name)
        }
        if (fail == "identity") throw IOException("identity")
        themedActivation(
            preloadFonts = { events += "fonts" },
            prepareTheme = { assertEquals("new", active); events += "theme" },
            install = { active = "new" },
            retire = { assertEquals("new", active); events += "close-old" },
            announce = {
                if (fail == "write") throw IOException("write")
                events += "load-ready"
            },
        )
    }

    @Test fun failedPreparationReleasesOnlyAcquiredResourcesInReverseOrder() {
        val old = start()
        for (fault in listOf("graphics", "session", "sounds", "identity")) {
            val request = launch.reopen()
            assertFailsWith<IOException> { prepare(request, fault) }
            launch.cancelReplacement(request)
            val acquired = listOf("graphics", "session", "sounds")
            assertEquals(acquired.take(if (fault == "identity") 3 else acquired.indexOf(fault) + 1)
                .asReversed().map { "close-$it" }, events)
            assertEquals("old", active)
            assertEquals(old, launch.generation)
            events.clear()
        }
    }

    @Test fun cancellationAndSupersessionRejectLateCallbacksEvenWithTheOriginalGeneration() {
        val old = start()
        val cancelled = launch.reopen()
        val late = prepare(cancelled)
        launch.cancelReplacement(cancelled)
        assertEquals(ActivationResult.STALE, launch.activate(cancelled.generation, late))
        late.close()
        val first = launch.reopen()
        val stale = prepare(first)
        val current = launch.reopen()
        assertNotEquals(first.generation, current.generation)
        assertEquals(ActivationResult.STALE, launch.activate(first.generation, stale))
        assertEquals(old, launch.generation)
        assertEquals("old", active)
        assertEquals(List(2) { listOf("close-sounds", "close-session", "close-graphics") }.flatten(), events)
        events.clear()
        val ready = prepare(current)
        assertTrue(events.isEmpty())
        assertEquals(ActivationResult.ACTIVE, launch.activate(current.generation, ready))
        assertEquals(ActivationResult.STALE, launch.activate(current.generation, ready))
        ready.close()
        assertEquals(listOf("close-old", "theme", "fonts", "load-ready"), events)
    }

    @Test fun postCommitFailurePropagatesWithoutRollingBackOrClosingTheNewMatch() {
        start()
        val request = launch.reopen()
        val candidate = prepare(request, "write")
        val failure = assertFailsWith<IOException> { launch.activate(request.generation, candidate) }
        candidate.close()
        assertEquals("write", failure.message)
        assertEquals(request.generation, launch.generation)
        assertEquals("new", active)
        assertEquals(listOf("close-old", "theme", "fonts"), events)
    }
}
