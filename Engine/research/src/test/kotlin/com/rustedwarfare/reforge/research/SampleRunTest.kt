package com.rustedwarfare.reforge.research

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.imageio.ImageIO
import org.hjson.JsonObject
import org.hjson.JsonValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SampleRunTest {
    @Test
    fun planMatchesExecutedInputAndHookDelegates() {
        val root = Files.createTempDirectory("samples")
        fun run(configuration: String): String {
            val sample = SampleRun("open", configuration, 53, 12, 1)
            val plan = sample.describe()
            val dir = root.resolve(configuration)
            val result = sample.execute(dir)
            assertEquals(plan, result.manifest.matchInputs.single())
            assertEquals(configuration == "delegate", sample.calls > 0)
            assertFails { sample.execute(dir) }
            return result.runs.single().finalStateSha256
        }
        assertEquals(run("default"), run("delegate"))
        val other = SampleRun("open", "soft", 53, 12, 1).describe()["effective"].asObject()
        assertEquals(false, other["config"].asObject()["enableOrca"].asBoolean())
    }

    @Test
    fun defaultWorkerCannotRunHostSamples() {
        val request = """{"op":"sample","scene":"open","configuration":"default","round":0,"steps":1,"seed":1}"""
        ResearchWorkerDaemon().use { worker ->
            assertEquals(false, JsonValue.readJSON(worker.handleLine(request).first).asObject()["ok"].asBoolean())
        }
        ResearchWorkerDaemon(samples = SampleSession(null)).use { worker ->
            fun ok(line: String) = JsonValue.readJSON(worker.handleLine(line).first).asObject()["ok"].asBoolean()
            assertTrue(ok(request))
            assertEquals(false, ok(request.replace("1}", "1.5}")))
            assertEquals(false, ok(request.replace("1}", "1,\"output\":\"bad\"}")))
        }
    }

    @Test
    fun sampleBindsWorldSeedAndRound() {
        for (scene in listOf("open", "coast", "gates")) {
            fun input(seed: Int, round: Int) = SampleRun(scene, "default", seed, 2, round).describe()
            val base = input(11, 0)
            assertNotEquals(base["sceneSha256"], input(12, 0)["sceneSha256"])
            assertNotEquals(base["run"], input(11, 1)["run"])
            assertTrue(base["trace"].asBoolean())
        }
        assertFails { SampleRun("open", "other", 1, 1, 0).describe() }
        assertFails { SampleRun("other", "default", 1, 1, 0).describe() }
    }

    @Test
    fun offlinePlotUsesOnlyHostTracesAndNamesBothSources() {
        val root = Files.createTempDirectory("offline")
        fun trace(name: String, scene: String = "open", seed: Int = 11, length: Int = 4): Path {
            val dir = root.resolve(name)
            SampleRun(scene, "default", seed, length, 0).execute(dir)
            return dir.resolve("match-0.jsonl.gz")
        }
        val file = trace("left")
        fun export(name: String, other: Path, role: String = "--host", flip: Boolean = false): JsonObject {
            val dir = root.resolve(name)
            val args = arrayOf(role, file.toString(), other.toString(), "p1-tank-00", dir.toString())
            TracePlot.main(if (flip) args + "--flip-y" else args)
            val image = ImageIO.read(dir.resolve("path.png").toFile())
            assertTrue(image.width > 0 && image.height > 0)
            return JsonValue.readJSON(Files.readString(dir.resolve("index.json"))).asObject()
        }
        assertFails { export("player", file, "--player") }
        assertFails { export("map", trace("gates", scene = "gates")) }
        assertFails { export("seed", trace("other", seed = 23)) }
        for (name in listOf("player", "map", "seed")) assertTrue(Files.notExists(root.resolve(name)))
        val control = export("control", file)
        assertTrue(control["firstFrame"].isNull && control["firstPosition"].isNull)
        val sides = control["sides"].asArray()
        assertEquals(2, sides.size())
        val left = sides[0].asObject()
        assertEquals(left["source"], sides[1].asObject()["source"])
        assertEquals(4, left["points"].asArray().size())
        assertEquals("march-p1-tank-00", left["commands"].asArray()[0].asObject().getString("id", ""))
        assertEquals("up", export("flipped", file, flip = true).getString("yAxis", ""))
        assertFails { export("control", file) }

        // A diagnostic subset carries a valid digest but cannot stand in for a complete run.
        val sparse = root.resolve("subset.gz")
        val lines = GZIPInputStream(Files.newInputStream(file)).bufferedReader().use { it.readLines() }
        val end = JsonValue.readJSON(lines.last()).asObject()
        val body = lines.filterIndexed { i, _ -> i != 2 && i < lines.lastIndex }.joinToString("\n", postfix = "\n")
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update((body + end["finalObservation"].asString()).toByteArray())
        end.set("sha256", ResearchStateHash.digestHex(digest)).set("count", 3)
        GZIPOutputStream(Files.newOutputStream(sparse)).bufferedWriter().use { it.write("$body$end\n") }
        assertFails { RunTraceComparator.compare(file, sparse) }
        val subset = export("gaps", sparse)
        val last = subset["sides"].asArray()[1].asObject()
        assertEquals("[1]", last["missingSteps"].toString())
        assertEquals(2, last["points"].asArray()[1].asObject()["step"].asInt())
        assertTrue(last["points"].asArray()[1].asObject()["breakBefore"].asBoolean())
        assertTrue(subset["firstFrame"].isNull)
        Files.write(sparse, Files.readAllBytes(sparse).dropLast(5).toByteArray())
        assertFails { export("broken", sparse) }
        assertTrue(Files.notExists(root.resolve("broken")))
    }

    @Test
    fun fractionalOrdinalsCannotBeTruncatedToValidSteps() {
        val root = Files.createTempDirectory("ordinals")
        val dir = root.resolve("sample")
        SampleRun("open", "default", 11, 4, 0).execute(dir)
        val file = dir.resolve("match-0.jsonl.gz")
        val source = GZIPInputStream(Files.newInputStream(file)).bufferedReader().use { it.readLines() }
        for (field in listOf("steps", "step", "count")) {
            val rows = source.map { JsonValue.readJSON(it).asObject() }
            when (field) {
                "steps" -> rows.first()["input"].asObject()["effective"].asObject().set(field, 4.5)
                "step" -> rows[2].set(field, 1.5)
                "count" -> rows.last().set(field, 4.5)
            }
            val invalid = root.resolve("$field.gz")
            val body = rows.dropLast(1).joinToString("\n", postfix = "\n")
            val end = rows.last()
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update((body + end["finalObservation"].asString()).toByteArray())
            end.set("sha256", ResearchStateHash.digestHex(digest))
            GZIPOutputStream(Files.newOutputStream(invalid)).bufferedWriter().use { it.write("$body$end\n") }
            val error = assertFailsWith<IllegalArgumentException> { RunTraceComparator.compare(file, invalid) }
            assertEquals("Invalid trace $field", error.message)
            val destination = root.resolve(field)
            val args = arrayOf("--host", invalid.toString(), invalid.toString(), "p1-tank-02", destination.toString())
            val plotError = assertFailsWith<IllegalArgumentException> { TracePlot.main(args) }
            assertEquals("Invalid trace $field", plotError.message)
            assertTrue(Files.notExists(destination))
        }
    }

    @Test
    fun plotSeparatesCoincidentUnitsAndRestartsStallHistoryAfterGaps() {
        val track = PlotTrack("b")
        fun add(step: Int) {
            val units = listOf("a", "b").joinToString(",") {
                """{"id":"$it","alive":true,"x":"0x1.0p0","y":"0x1.0p1","target":{}}"""
            }
            val row = JsonValue.readJSON("""{"step":$step,"units":[$units],"submission":[]}""").asObject()
            track.observe(row)
        }
        for (step in 0..120) add(step)
        assertEquals(121, track.points.size)
        assertTrue(track.points.last().stalled)
        add(122)
        assertTrue(track.points.last().breakBefore && !track.points.last().stalled)
    }
}
