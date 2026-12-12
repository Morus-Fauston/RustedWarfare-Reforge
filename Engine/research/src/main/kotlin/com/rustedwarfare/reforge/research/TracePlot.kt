package com.rustedwarfare.reforge.research

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.hypot
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue

internal data class PlotPoint(
    val step: Int, val x: Double, val y: Double, val stalled: Boolean, val breakBefore: Boolean,
)

internal class PlotTrack(val unit: String) {
    val points = mutableListOf<PlotPoint>()
    val commands = mutableListOf<Map<String, Any>>()
    val missingSteps = mutableListOf<Int>()
    val absent = mutableListOf<Int>()
    private var active = 0

    fun observe(row: JsonObject) {
        val step = row["step"].asInt()
        for ((ordinal, item) in row["submission"].asArray().withIndex()) {
            val action = item.asObject()["action"].asObject()
            if (action["unitId"] == JsonValue.valueOf(unit)) {
                commands.add(mapOf("step" to step, "ordinal" to ordinal, "id" to action["actionId"].asString()))
            }
        }
        val matches = row["units"].asArray().filter { it.asObject().getString("id", "") == unit }
        require(matches.size <= 1) { "Duplicate unit at $step" }
        val sample = matches.firstOrNull()?.asObject()
        if (sample == null || !sample["alive"].asBoolean()) {
            absent.add(step)
            return
        }
        val x = sample["x"].asString().toDouble()
        val y = sample["y"].asString().toDouble()
        require(x.isFinite() && y.isFinite())
        val gap = points.lastOrNull()?.step != step - 1
        if (gap) active = 0
        // Same active-target window as KinematicsMetrics. No history across an unknown interval.
        val moving = !sample["target"].isNull
        val stalled = moving && active >= 120 && points[points.size - 120].let {
            hypot(x - it.x, y - it.y) < 12.0
        }
        active = if (moving) active + 1 else 0
        points.add(PlotPoint(step, x, y, stalled, gap))
    }
}

internal data class PlotSide(val input: JsonObject, val track: PlotTrack, val source: String) {
    val label = input["configLabel"].asString()
    fun index() = JsonObject().add("source", source).add("configuration", label)
        .add("run", input["run"]).add("match", input["match"]).add("sceneSha256", input["sceneSha256"])
        .add("commands", InputCodec.value(track.commands)).add("missingSteps", InputCodec.value(track.missingSteps))
        .add("absentOrDead", InputCodec.value(track.absent))
        .add("points", JsonArray().apply {
            for (p in track.points) add(JsonObject().add("step", p.step).add("x", InputCodec.value(p.x))
                .add("y", InputCodec.value(p.y)).add("breakBefore", p.breakBefore).add("stalled", p.stalled))
        })
}

/**
 * Offline, host files only. Never provide these files or plots through a player connection.
 * Run TracePlot --host LEFT.gz RIGHT.gz UNIT NEW_DIRECTORY [--flip-y] with the worker classpath.
 * The index refers to zero-based steps and submission ordinals. With sealed sparse traces,
 * differences refer only to observed common steps. The strict comparator still rejects gaps.
 */
object TracePlot {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size in 5..6 && args[0] == "--host" && (args.size == 5 || args[5] == "--flip-y")) {
            "Expected --host LEFT.gz RIGHT.gz UNIT NEW_DIRECTORY [--flip-y]"
        }
        RunTraceReader(Path.of(args[1]), plotSubset = true).use { left ->
            RunTraceReader(Path.of(args[2]), plotSubset = true).use { right ->
                export(listOf(left, right), args[3], Path.of(args[4]), args.size == 6)
            }
        }
    }

    private fun export(readers: List<RunTraceReader>, unit: String, output: Path, flip: Boolean) {
        val headers = readers.map { it.header() }
        val inputs = headers.map { it["input"].asObject() }
        val effective = inputs.map { it["effective"].asObject() }
        val scene = effective.first()["scene"].asObject()
        val axes = scene["coordinates"].asObject()
        require(axes.getString("xAxis", "") == "x-right" && axes.getString("yAxis", "") == "y-down" &&
            axes.getString("origin", "") == "top-left" && axes.getString("unit", "") == "world-unit")
        require(headers.all { it.getString("units", "") == "scene coordinates, sim-tick, degrees, IEEE hex strings, decimal int64" })
        require(inputs.all { it.getString("advanceDelta", "") == "1 sim-tick" })
        for (field in listOf("run", "match", "sceneSha256")) require(inputs[0][field] == inputs[1][field]) { field }
        for (field in listOf("scene", "seed", "steps")) require(effective[0][field] == effective[1][field]) { field }

        val steps = effective.first()["steps"].asInt()
        val tracks = readers.map { PlotTrack(unit) }
        val rows = readers.map { it.advance() }.toMutableList()
        var firstFrame: JsonObject? = null
        var firstPosition: Int? = null
        for (step in 0 until steps) {
            fun consume(i: Int): JsonObject? {
                val row = rows[i]
                if (row == null || row["step"].asInt() != step) {
                    tracks[i].missingSteps.add(step)
                    return null
                }
                tracks[i].observe(row)
                rows[i] = readers[i].advance()
                return row
            }
            val a = consume(0)
            val b = consume(1)
            if (firstFrame == null && a != null && b != null) {
                for (stage in traceStages + "time") {
                    if (a[stage] == b[stage]) continue
                    firstFrame = difference(a[stage], b[stage], stage).add("step", step)
                    break
                }
            }
            val left = tracks[0].points.lastOrNull()
            val right = tracks[1].points.lastOrNull()
            if (firstPosition == null && left?.step == step && right?.step == step &&
                (left.x != right.x || left.y != right.y)) firstPosition = step
        }
        val sides = readers.mapIndexed { i, reader ->
            reader.finish()
            PlotSide(inputs[i], tracks[i], reader.source)
        }
        require(tracks.any { it.points.isNotEmpty() }) { "No live observations of $unit" }
        val inputDelta = if (effective[0] == effective[1]) JsonValue.NULL
            else difference(effective[0], effective[1], "input")
        val index = JsonObject().add("format", "trace-plot/1").add("unit", unit)
            .add("seed", effective[0]["seed"]).add("steps", steps).add("yAxis", if (flip) "up" else "down")
            .add("firstInput", inputDelta).add("environmentChanged", headers[0]["environment"] != headers[1]["environment"])
            .add("firstFrame", firstFrame ?: JsonValue.NULL).add("firstPosition", InputCodec.value(firstPosition))
            .add("sides", JsonArray().add(sides[0].index()).add(sides[1].index()))
        Files.createDirectory(output)
        val plot = TraceChart(sides, flip, output)
        val views = JsonArray().add(plot.draw("path", 0 until steps, null))
        fun detail(name: String, step: Int, field: String? = null) {
            val window = maxOf(0, step - 12)..minOf(steps - 1, step + 12)
            views.add(plot.draw(name, window, step, field))
        }
        firstFrame?.let { detail("frame", it["step"].asInt(), it["field"].asString()) }
        firstPosition?.let { detail("position", it) }
        tracks.mapNotNull { t -> t.points.firstOrNull { it.stalled }?.step }.minOrNull()?.let { detail("stall", it) }
        Files.writeString(output.resolve("index.json"), index.add("views", views).toString() + "\n")
    }

    private fun difference(a: JsonValue, b: JsonValue, stage: String): JsonObject {
        val (field, left, right) = RunTraceComparator.firstField(a, b, stage)
        return JsonObject().add("field", field).add("left", left).add("right", right)
    }
}
