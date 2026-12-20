package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import java.nio.file.Path
import kotlinx.serialization.json.JsonObject

/** Deliver live client diagnostics in the existing callback order to focused mechanism tests. */
internal class SessionSamples(
    private val inputs: Path,
    private val plan: Path,
    private val output: Path = Path.of(System.getProperty("java.io.tmpdir")),
) {
    fun collect(keep: (JsonObject) -> Boolean = { true }): List<JsonObject> =
        buildList { this@SessionSamples.forEach { if (keep(it)) add(it) } }

    fun forEach(consume: (JsonObject) -> Unit) {
        var sequence = 0L
        val evidence = ClientEvidence { kind, values ->
            val header = obj("sequence" to n(sequence++), "kind" to s(kind), "generation" to n(1))
            consume(JsonObject(header + values.mapValues { PlatformSessionRunner.encode(it.value) }))
        }
        PlatformSessionRunner.run(inputs, plan, output, evidence)
    }
}

internal val allScenarioFormats: Boolean
    get() = System.getProperty("scenario.allFormats", "false").toBooleanStrict()

// JSON is the registered representative. Mixed packages are never aliases.
internal fun scenarioFormats(representative: String = "json"): List<String> =
    if (allScenarioFormats) listOf("ini", "json", "hjson") else listOf(representative)
