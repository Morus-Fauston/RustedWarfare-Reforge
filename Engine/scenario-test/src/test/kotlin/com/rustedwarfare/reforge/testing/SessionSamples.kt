package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import java.nio.file.Path
import kotlinx.serialization.json.JsonObject

/** Deliver live client diagnostics in the existing callback order to focused mechanism tests. */
internal class SessionSamples(private val inputs: Path, private val plan: Path, private val output: Path) {
    fun forEach(consume: (JsonObject) -> Unit) {
        var sequence = 0L
        val evidence = ClientEvidence { kind, values ->
            val header = obj("sequence" to n(sequence++), "kind" to s(kind), "generation" to n(1))
            consume(JsonObject(header + values.mapValues { PlatformSessionRunner.encode(it.value) }))
        }
        PlatformSessionRunner.run(inputs, plan, output, evidence)
    }
}
