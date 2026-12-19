package com.rustedwarfare.reforge.testing.perf

import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.PathSearchSample
import com.rustedwarfare.reforge.testing.perf.PathPerfBatch.developmentIdentity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * JSONL serialization, summary percentile aggregation, and environment metadata builders
 * extracted from [PathPerfBatch].
 */
internal object PathPerfBatchReporting {
    fun serializeBatch(batch: PathPerfBatch.PathPerfBatchResult, correctnessPass: Boolean = true): List<String> {
        PathPerfBatch.requireDevelopment(batch.geometryVersion)
        val lines = ArrayList<String>(2 + batch.samples.size + batch.units.size)
        lines += buildJsonObject {
            developmentIdentity(batch.geometryVersion)
            put("kind", "batch")
            put("scenarioKey", batch.scenarioKey)
            put("n", batch.n)
            put("round", batch.round)
            put("samples", batch.samples.size)
            put("actualSearchCalls", batch.actualSearchCalls)
            put("submitBatchNanos", batch.submitBatchNanos)
            put("advanceNanos", batch.advanceNanos)
            put("gcAvailable", batch.gcAvailable)
            put("gcCollectionCountDelta", batch.gcCollectionCountDelta)
            put("gcCollectionTimeMillisDelta", batch.gcCollectionTimeMillisDelta)
            put("heapUsedBeforeBytes", batch.heapUsedBeforeBytes)
            put("heapUsedAfterBytes", batch.heapUsedAfterBytes)
            put("requestCount", batch.requestCount)
            put("acceptedMoves", batch.acceptedMoves)
            put("reuseCount", batch.reuseCount)
            put("replanCount", batch.replanCount)
            put("stepIndex", batch.stepIndex)
            put("simulationTime", batch.simulationTime)
            put("correctnessPass", correctnessPass)
            put("diagnosticsEnabled", batch.diagnosticsEnabled)
            putJsonArray("events") {
                batch.events.forEach { event ->
                    add(buildJsonObject {
                        put("kind", event.kind)
                        if (event.unitId != null) put("unitId", event.unitId) else put("unitId", JsonNull)
                    })
                }
            }
            putJsonArray("actionResults") {
                batch.actionResults.forEach { result ->
                    add(buildJsonObject {
                        put("actionId", result.actionId)
                        put("accepted", result.accepted)
                        if (result.errorCode != null) put("errorCode", result.errorCode) else put("errorCode", JsonNull)
                    })
                }
            }
        }.toString()
        for (sample in batch.samples) {
            lines += buildJsonObject {
                developmentIdentity(batch.geometryVersion)
                put("kind", "sample")
                put("scenarioKey", batch.scenarioKey)
                put("n", batch.n)
                put("round", batch.round)
                sampleJson(sample).forEach { (key, value) -> put(key, value) }
            }.toString()
        }
        for (unit in batch.units) {
            lines += unitJson(unit, batch, null).toString()
        }
        return lines
    }

    fun unitJson(unit: PathPerfBatch.UnitPathOutcome, batch: PathPerfBatch.PathPerfBatchResult, side: String?): JsonObject =
        buildJsonObject {
            developmentIdentity(batch.geometryVersion)
            put("kind", "unit")
            if (side != null) put("side", side)
            put("scenarioKey", batch.scenarioKey)
            put("n", batch.n)
            put("round", batch.round)
            put("unitId", unit.unitId)
            put("ownerPlayerId", unit.ownerPlayerId)
            put("typeId", unit.typeId)
            put("heading", unit.heading)
            put("speed", unit.speed)
            put("angularVelocity", unit.angularVelocity)
            put("movementState", unit.movementState)
            put("position", buildJsonObject {
                put("x", unit.position.x)
                put("y", unit.position.y)
            })
            if (unit.moveTarget != null) {
                put("moveTarget", buildJsonObject {
                    put("x", unit.moveTarget.x)
                    put("y", unit.moveTarget.y)
                })
            } else {
                put("moveTarget", JsonNull)
            }
            putJsonArray("pathPoints") {
                unit.pathPoints.forEach { point ->
                    add(buildJsonObject {
                        put("x", point.x)
                        put("y", point.y)
                    })
                }
            }
        }

    fun writeRawControl(
        output: Path,
        enabled: PathPerfBatch.PathPerfBatchResult,
        control: PathPerfBatch.PathPerfBatchResult,
        scenarioKey: String,
        count: Int,
        sameState: Boolean,
    ) {
        val dir = output.resolve("control")
        if (!Files.exists(dir)) Files.createDirectory(dir)
        val file = dir.resolve("$scenarioKey-n$count.jsonl")
        val lines = ArrayList<String>()
        lines += buildJsonObject {
            developmentIdentity()
            put("kind", "control")
            put("scenarioKey", scenarioKey)
            put("n", count)
            put("sameGameplayState", sameState)
        }.toString()
        enabled.units.forEach { unit -> lines += unitJson(unit, enabled, "enabled").toString() }
        control.units.forEach { unit -> lines += unitJson(unit, control, "off").toString() }
        Files.write(file, lines, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    }

    fun writeRaw(output: Path, batch: PathPerfBatch.PathPerfBatchResult) {
        val file = output.resolve("raw").resolve("${batch.scenarioKey}-n${batch.n}-round${batch.round}.jsonl")
        Files.write(file, serializeBatch(batch), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    }

    private fun sampleJson(sample: PathSearchSample): JsonObject = buildJsonObject {
        put("actionId", sample.actionId)
        put("unitId", sample.unitId)
        put("reason", sample.reason.name)
        put("executionStep", sample.executionStep?.let(::JsonPrimitive) ?: JsonNull)
        put("preservedPrefixPointCount", sample.preservedPrefixPointCount)
        put("searchStart", sample.searchStart?.let { start -> buildJsonObject {
            put("x", start.x); put("y", start.y)
        } } ?: JsonNull)
        put("searchTarget", sample.searchTarget?.let { target -> buildJsonObject {
            put("x", target.x); put("y", target.y)
        } } ?: JsonNull)
        put("outcome", sample.outcome.name)
        put("usedPlayerKnowledge", sample.usedPlayerKnowledge)
        if (sample.scheduledStep != null) {
            put("scheduledStep", sample.scheduledStep)
        } else {
            put("scheduledStep", JsonNull)
        }
        put("inputPreparationNanos", sample.inputPreparationNanos)
        put("searchNanos", sample.searchNanos)
        put("actualSearchCalls", sample.actualSearchCalls)
        put("candidatesChecked", sample.candidatesChecked)
        put("popped", sample.popped)
        put("expanded", sample.expanded)
        put("enqueued", sample.enqueued)
        put("neighborsChecked", sample.neighborsChecked)
        put("heuristicCalls", sample.heuristicCalls)
        put("pathPointCount", sample.pathPointCount)
    }

    fun summarize(batches: List<PathPerfBatch.PathPerfBatchResult>): List<PathPerfBatch.SummaryRow> {
        batches.forEach { PathPerfBatch.requireDevelopment(it.geometryVersion) }
        val rows = ArrayList<PathPerfBatch.SummaryRow>()
        for (scenario in PathPerfBatch.SCENARIOS) {
            for (count in PathPerfBatch.COUNTS) {
                for (phase in listOf("initial", "warmup", "measured")) {
                    val selected = batches.filter {
                        it.scenarioKey == scenario && it.n == count && phaseMatches(phase, it.round)
                    }
                    if (selected.isEmpty()) continue
                    val search = selected.flatMap { batch -> batch.samples.map { it.searchNanos } }
                    val batchNanos = selected.map { it.advanceNanos }
                    rows += PathPerfBatch.SummaryRow(
                        scenario, count, phase, selected.size, selected.sumOf { it.samples.size },
                        search.size, PathPerfBatch.nearestRank(search, 0.50), PathPerfBatch.nearestRank(search, 0.95), search.maxOrNull() ?: 0L,
                        batchNanos.size, PathPerfBatch.nearestRank(batchNanos, 0.50), PathPerfBatch.nearestRank(batchNanos, 0.95), batchNanos.maxOrNull() ?: 0L,
                    )
                }
            }
        }
        return rows
    }

    private fun phaseMatches(phase: String, round: Int): Boolean = when (phase) {
        "initial" -> round == 0
        "warmup" -> round in 1..2
        "measured" -> round in PathPerfBatch.MEASURE_ROUNDS
        else -> false
    }

    fun buildSummary(batches: List<PathPerfBatch.PathPerfBatchResult>): JsonArray =
        buildJsonArray {
            summarize(batches).forEach { row ->
                add(buildJsonObject {
                    developmentIdentity()
                    put("scenarioKey", row.scenarioKey)
                    put("n", row.n)
                    put("phase", row.phase)
                    put("rounds", row.rounds)
                    put("samples", row.samples)
                    put("searchSamples", row.searchSamples)
                    put("searchP50Nanos", row.searchP50Nanos)
                    put("searchP95Nanos", row.searchP95Nanos)
                    put("searchMaxNanos", row.searchMaxNanos)
                    put("batchSamples", row.batchSamples)
                    put("batchP50Nanos", row.batchP50Nanos)
                    put("batchP95Nanos", row.batchP95Nanos)
                    put("batchMaxNanos", row.batchMaxNanos)
                })
            }
        }

    fun buildEnvironment(unitSha256: String, definition: UnitDefinition, repo: Path): String {
        val gcs = runCatching { ManagementFactory.getGarbageCollectorMXBeans() }.getOrNull()
        val runtime = Runtime.getRuntime()
        val heapUsed = runtime.totalMemory() - runtime.freeMemory()
        return buildJsonObject {
            developmentIdentity()
            put("javaVersion", System.getProperty("java.version"))
            put("javaVendor", System.getProperty("java.vendor"))
            put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"))
            put("processors", runtime.availableProcessors())
            put("heapUsedBytes", heapUsed)
            put("heapTotalBytes", runtime.totalMemory())
            put("heapSource", "Runtime heapUsed snapshot, not allocated/RSS peak")
            put("gcAvailable", gcs != null)
            if (gcs == null) {
                put("gc", "unavailable")
            } else {
                putJsonArray("gc") {
                    gcs.forEach { gc ->
                        add(buildJsonObject {
                            put("name", gc.name)
                            put("collectionCount", gc.collectionCount)
                            put("collectionTimeMillis", gc.collectionTime)
                        })
                    }
                }
            }
            put("unitSha256", unitSha256)
            put("unitRadius", definition.radius)
            put("unitIni", definition.id)
            put("repoRoot", repo.toString())
            put("runnerClass", PathPerfBatch::class.java.name)
            put("pathAlgorithm", "natural-direct-then-four-neighbour-grid.v1")
            put("pathValidator", "fixed-fixture-half-open-center-rational.v3-development")
            put("independentGeometryApi", "MotionCenterGeometry.exact-binary64-BigInteger-rational-partition")
            put("javaDesktopModulePresent", ModuleLayer.boot().findModule("java.desktop").isPresent)
            put("round0Note", "round0 is the group's first batch in this JVM, not an independent fresh-JVM cold start")
            put("measurementRounds", "3..7")
            put("warmupRounds", "1..2")
        }.toString()
    }
}
