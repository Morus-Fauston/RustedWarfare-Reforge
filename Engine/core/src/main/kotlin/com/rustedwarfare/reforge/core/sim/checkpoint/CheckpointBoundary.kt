package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/** One host thread advances the match. Reentrant calls (including AI callbacks) cannot export a half step. */
internal class CheckpointBoundary {
    private var busy = false
    private var failed = false

    @Synchronized
    fun advance(run: () -> Observation): Observation {
        check(!busy)
        busy = true
        failed = true
        try {
            return run().also { failed = false }
        } finally {
            busy = false
        }
    }

    @Synchronized
    fun <T> capture(context: SimulationContext, write: () -> T): T {
        check(!busy && !failed && !context.isClosed && context.hasAdvanced && context.committedObservation != null) {
            "A checkpoint requires a committed simulation step"
        }
        busy = true
        try {
            return write()
        } finally {
            busy = false
        }
    }
}

internal fun <T> SimulationContext.atCheckpointBoundary(write: () -> T): T = checkpointBoundary.capture(this, write)
