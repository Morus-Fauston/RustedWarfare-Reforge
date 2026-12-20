package com.rustedwarfare.reforge.testing

import java.nio.file.Path
import kotlinx.serialization.json.JsonObject

/** Drive the same core and independent normalized reader as the public matrix, without an archive. */
internal fun checkCoreSamples(
    scenario: Path,
    contract: Path,
    timeoutMillis: Long = 120_000,
    consume: (JsonObject) -> Unit = {},
) {
    val started = System.nanoTime()
    val inputs = CaseInputs(scenario, contract)
    val input = ScenarioReader.load(scenario, contract)
    TraceComparator.validateContract(input.scenarioDocument, input.contractDocument)
    val reader = TraceComparator.StreamEvaluator(input.scenarioDocument, input.contractDocument, live = true)
    val independent = Recompare(input, null)
    var line = 0
    driveCore(input, scenario.fileName.toString()) { row ->
        check(!Thread.currentThread().isInterrupted && (System.nanoTime() - started) / 1_000_000 < timeoutMillis)
        reader.accept(row)
        reader.checkStream()
        line++
        independent.accept(normalizeRecord(row, line, if (line > 1) input.core.coordinateModel.id else null,
            if (line > 1) input.core.timeModel.id else null))
        consume(row)
    }
    reader.finishLive()
    independent.finish()
    inputs.verify()
    check(sha256(scenario) == input.scenarioIdentity.sha256 && sha256(contract) == input.contractIdentity.sha256) {
        "Parsed scenario or contract does not match the input"
    }
    check(input.identities.all { sha256(it.path) == it.sha256 }) { "Content changed during execution" }
}

/** Only collect when a focused test needs random access for mutations or cross-format comparisons. */
internal fun coreSamples(scenario: Path, contract: Path): List<JsonObject> =
    buildList { checkCoreSamples(scenario, contract) { add(it) } }
