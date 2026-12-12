package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.sim.Observation
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.StepSample
import com.rustedwarfare.reforge.core.sim.UnitObservation
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue

private const val FORMAT = "kinematics-trace/2"
internal val traceStages = listOf(
    "submission", "planning", "searches", "container", "slots", "motion", "units",
    "projectiles", "work", "results", "events", "passages",
)

internal fun unitRow(unit: UnitObservation) = with(unit) {
    JsonObject().add("id", unitId).add("owner", ownerPlayerId).add("type", typeId).add("alive", alive)
        .add("x", InputCodec.value(position.x)).add("y", InputCodec.value(position.y))
        .add("heading", InputCodec.value(heading)).add("speed", InputCodec.value(speed))
        .add("slideVelocity", InputCodec.value(flightPose?.velocity ?: hoverPose?.velocity))
        .add("height", InputCodec.value(height)).add("health", InputCodec.value(health))
        .add("target", InputCodec.value(moveTarget)).add("movement", movementState.name)
        .add("constructionProgress", InputCodec.value(constructionProgress))
        .add("constructionTarget", InputCodec.value(constructionTargetId))
        .add("tasks", InputCodec.value(tasks)).add("arrival", InputCodec.value(moveArrival))
        .add("pathLength", pathPoints.size).add("waypoint", InputCodec.value(pathPoints.firstOrNull()))
}

private fun semantic(rows: JsonArray): JsonObject = JsonObject().apply {
    for (row in rows.sortedBy { it.asObject()["id"].asString() }) {
        val id = row.asObject()["id"].asString()
        require(get(id) == null) { "Duplicate entity: " + id }
        add(id, row)
    }
}

private fun frame(
    step: StepSample,
    obs: Observation,
    context: SimulationContext?,
    passages: List<PassageEvent>,
): JsonObject {
    val commands = JsonArray()
    for ((action, group, result) in step.submissions) {
        commands.add(JsonObject().add("action", InputCodec.value(action))
            .add("group", InputCodec.value(group)).add("admission", InputCodec.value(result)))
    }
    val buckets = JsonArray()
    step.buckets.forEach {
        buckets.add(JsonObject().add("capacity", it.capacity).add("keys", InputCodec.value(it.keys)))
    }
    val units = JsonArray()
    obs.units.forEach { units.add(unitRow(it)) }
    val projectiles = JsonArray()
    obs.projectiles.forEach {
        projectiles.add(JsonObject().add("id", it.objectId.toString())
            .add("x", InputCodec.value(it.position.x)).add("y", InputCodec.value(it.position.y))
            .add("height", InputCodec.value(it.height)))
    }
    val planning = context?.drainPlanningWorkDiagnostics(context.world).orEmpty()
    val searches = JsonArray()
    val durations = JsonArray()
    for (sample in context?.drainPathDiagnostics(context.world).orEmpty()) {
        val facts = InputCodec.value(sample).asObject()
        facts.remove("inputPreparationNanos")
        facts.remove("searchNanos")
        searches.add(facts)
        durations.add(JsonArray().add(sample.inputPreparationNanos.toString()).add(sample.searchNanos.toString()))
    }
    val motion = JsonArray()
    for (sample in context?.drainMotionDiagnostics(context.world).orEmpty()) {
        motion.add(JsonObject().add("unit", sample.unitId).add("origin", InputCodec.value(sample.originMoveId))
            .add("commandTarget", InputCodec.value(sample.commandTargetBefore))
            .add("before", InputCodec.value(sample.positionBefore)).add("completed", sample.normalCompletion)
            .add("terrain", sample.terrainDisposition.name).add("contactLimited", sample.unitContactLimited)
            .add("aim", InputCodec.value(sample.steeringAim)))
    }
    val transitions = JsonArray()
    passages.forEach { transitions.add(it.json()) }
    return JsonObject().add("step", step.step).add("time", InputCodec.value(obs.simulationTime))
        .add("submission", commands).add("planning", InputCodec.value(planning))
        .add("searches", searches).add("searchDurationsNs", durations).add("motion", motion)
        .add("passages", transitions).add("container", buckets).add("slots", InputCodec.value(step.slots))
        .add("units", units).add("projectiles", projectiles)
        .add("work", InputCodec.value(obs.construction?.workers.orEmpty()))
        .add("results", InputCodec.value(obs.actionResults)).add("events", InputCodec.value(obs.events))
}

private fun summaries(row: JsonObject): JsonObject = JsonObject().apply {
    for (key in traceStages) add(key, sha256(row[key].asArray().toString()))
    for (key in listOf("units", "projectiles")) add(key + "ById", sha256(semantic(row[key].asArray()).toString()))
}

internal class RunTraceWriter(directory: Path, match: Int) : Closeable {
    private val output = GZIPOutputStream(
        Files.newOutputStream(Files.createDirectories(directory).resolve("match-$match.jsonl.gz"), StandardOpenOption.CREATE_NEW),
    ).bufferedWriter()
    private val digest = MessageDigest.getInstance("SHA-256")
    private var count = 0

    private fun write(row: JsonObject) {
        val line = row.toString() + "\n"
        digest.update(line.toByteArray())
        output.write(line)
    }

    fun begin(receipt: JsonObject, host: HostFingerprint) {
        val environment = JsonObject().add("os", host.osName).add("arch", host.osArch)
            .add("version", host.osVersion).add("processors", host.availableProcessors)
            .add("vendor", host.jvmVendor).add("jvm", host.jvmVersion).add("maxHeapBytes", host.maxHeapBytes.toString())
        write(JsonObject().add("format", FORMAT).add("input", receipt).add("environment", environment)
            .add("ordinal", "zero-based array index in each step and stage")
            .add("units", "scene coordinates, sim-tick, degrees, IEEE hex strings, decimal int64")
            .add("coverage", "host submissions, planning, motion, slots, published tasks, projectiles, results, events and passages")
            .add("searchDurationsNs", "preparation and search by ordinal, excluded from deterministic comparison"))
    }

    fun record(
        sample: StepSample,
        obs: Observation,
        context: SimulationContext? = null,
        passages: List<PassageEvent> = emptyList(),
    ) {
        require(sample.step == count.toLong() && obs.stepIndex == sample.step)
        val row = frame(sample, obs, context, passages)
        write(row.add("sha256", summaries(row)))
        count++
    }

    fun finish(expected: Int, finalState: String) {
        require(count == expected)
        digest.update(finalState.toByteArray())
        output.write(JsonObject().add("count", count).add("finalObservation", finalState)
            .add("sha256", ResearchStateHash.digestHex(digest)).toString() + "\n")
    }

    override fun close() = output.close()
}

/** Stream to the end even after a difference. A prefix is never a valid comparison. */
internal class RunTraceReader(file: Path, private val plotSubset: Boolean = false) : Closeable {
    private val input = Files.newInputStream(file).let { stream ->
        try {
            GZIPInputStream(stream).bufferedReader()
        } catch (failure: java.io.IOException) {
            stream.close()
            throw failure
        }
    }
    private val digest = MessageDigest.getInstance("SHA-256")
    private var count = 0
    private var expected = -1
    private var previous = -1
    private var earlyEnd: JsonObject? = null
    lateinit var source: String
        private set

    private fun next(allowEnd: Boolean = false): JsonObject {
        val line = requireNotNull(input.readLine()) { "Incomplete trace at $count" }
        val row = JsonValue.readJSON(line).asObject()
        if (allowEnd && row["finalObservation"] != null) earlyEnd = row
        else digest.update((line + "\n").toByteArray())
        return row
    }

    // Hjson narrows numbers on asInt(), including fractional and out-of-range values.
    private fun ordinal(record: JsonObject, field: String): Int {
        val value = record[field]
        require(value != null && value.isNumber && value.asDouble() == value.asInt().toDouble() &&
            value.asInt() >= 0) { "Invalid trace $field" }
        return value.asInt()
    }

    fun header(): JsonObject {
        val row = next()
        require(row.getString("format", "") == FORMAT)
        val identity = row["input"].asObject()
        expected = ordinal(identity["effective"].asObject(), "steps")
        require(expected > 0 && identity["requested"].isObject && identity["missing"].isArray)
        return row
    }

    fun advance(): JsonObject? {
        if (count == expected || earlyEnd != null) return null
        val row = next(allowEnd = plotSubset)
        if (earlyEnd != null) return null
        val step = ordinal(row, "step")
        require(step > previous && step < expected && (plotSubset || step == count)) {
            "Missing or repeated step at $count"
        }
        previous = step
        require(row["searchDurationsNs"].asArray().size() == row["searches"].asArray().size())
        require(row["time"].isString && summaries(row) == row["sha256"]) { "Invalid stage at $count" }
        count++
        return row
    }

    fun finish(): String {
        val end = earlyEnd ?: JsonValue.readJSON(requireNotNull(input.readLine())).asObject()
        digest.update(end["finalObservation"].asString().toByteArray())
        val hash = ResearchStateHash.digestHex(digest)
        require((count == expected || plotSubset && earlyEnd != null) && ordinal(end, "count") == count)
        require(hash == end["sha256"].asString() && input.readLine() == null) { "Trace integrity failure" }
        source = hash
        return end["finalObservation"].asString().also { require(it.matches(Regex("[a-f0-9]{64}"))) }
    }

    override fun close() = input.close()
}

data class FieldDifference(
    val step: Long?,
    val stage: String,
    val field: String,
    val left: String,
    val right: String,
)

data class TraceComparison(
    val requestChanged: Boolean,
    val environmentChanged: Boolean,
    val first: FieldDifference?,
    val firstByStage: List<FieldDifference>,
    val missing: List<String>,
)

object RunTraceComparator {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) { "Expected two match trace paths" }
        println(compare(Path.of(args[0]), Path.of(args[1])))
    }

    fun compare(left: Path, right: Path): TraceComparison = RunTraceReader(left).use { a ->
        RunTraceReader(right).use { b ->
            val x = a.header()
            val y = b.header()
            val one = x["input"].asObject()
            val two = y["input"].asObject()
            val found = linkedMapOf<String, FieldDifference>()
            fun check(stage: String, l: JsonValue?, r: JsonValue?, step: Long? = null) {
                if (stage in found || l == r) return
                val delta = firstField(l, r, stage)
                found[stage] = FieldDifference(step, stage, delta.first, delta.second, delta.third)
            }
            check("input", one["effective"], two["effective"])
            while (true) {
                val l = a.advance()
                val r = b.advance()
                if (l == null && r == null) break
                val step = (l ?: checkNotNull(r))["step"].asLong()
                for (stage in traceStages + "time") {
                    check(stage, l?.get(stage), r?.get(stage), step)
                    if (l != null && r != null && (stage == "units" || stage == "projectiles") &&
                        l["sha256"].asObject()[stage + "ById"] != r["sha256"].asObject()[stage + "ById"]
                    ) {
                        check(stage + "ById", semantic(l[stage].asArray()), semantic(r[stage].asArray()), step)
                    }
                }
            }
            check("finalObservation", JsonValue.valueOf(a.finish()), JsonValue.valueOf(b.finish()))
            TraceComparison(
                one["requested"] != two["requested"], x["environment"] != y["environment"],
                found.values.firstOrNull(), found.values.toList(),
                (one["missing"].asArray() + two["missing"].asArray()).map { it.asString() }.distinct(),
            )
        }
    }

    internal fun firstField(a: JsonValue?, b: JsonValue?, key: String): Triple<String, String, String> {
        if (a != null && b != null) {
            if (a.isObject && b.isObject) {
                val x = a.asObject()
                val y = b.asObject()
                for (name in (x.names() + y.names()).distinct()) {
                    if (x[name] != y[name]) return firstField(x[name], y[name], "$key.$name")
                }
            }
            if (a.isArray && b.isArray) {
                val x = a.asArray()
                val y = b.asArray()
                for (i in 0 until maxOf(x.size(), y.size())) {
                    val l = if (i < x.size()) x[i] else null
                    val r = if (i < y.size()) y[i] else null
                    if (l != r) return firstField(l, r, "$key[$i]")
                }
            }
        }
        return Triple(key, a?.toString() ?: "<absent>", b?.toString() ?: "<absent>")
    }
}
