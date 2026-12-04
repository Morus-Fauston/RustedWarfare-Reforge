package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.*
import kotlin.test.*

class HeavyMechSessionAndScenarioTest {
    // Merged from HeavyMechProductionSessionTest
    @Test fun three_format_formal_sessions_build_upgrade_and_produce_before_real_ground_and_air_combat() {
        val root = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
        for (format in listOf("ini", "json", "hjson")) {
            val output = TestArchives.directory("RWRE_P005_ARCHIVE_ROOT", javaClass, "production-$format").resolve("run")
            val plan = root.resolve("platform/scenarios/heavy-mech-$format-production-chain.json")
            val steps = readObject(plan).arrayAt("intents").sumOf { it.jsonObject["waitSteps"]?.jsonPrimitive?.long ?: 0L }
            PlatformSessionRunner.run(root.resolve("inputs/heavy-mech-production/$format"), plan, output)
            var sample: JsonObject? = null
            var first: JsonObject? = null
            var count = 0L
            var factoryId: String? = null
            var heavyId: String? = null
            var activeIntent: String? = null
            var shieldHits = 0
            val stopShields = mutableListOf<Float>()
            val fired = mutableSetOf<String>()
            val observedDead = mutableSetOf<String>()
            val actions = mutableListOf<JsonObject>()
            val stages = mutableMapOf<String, JsonObject>()
            Files.newBufferedReader(output.resolve("client-diagnostic.jsonl")).useLines { lines -> lines.forEach { line ->
                val row = json.parseToJsonElement(line).jsonObject
                when (row["kind"]) {
                    s("observation") -> {
                        val current = row.objectAt("sample")
                        sample = current
                        if (first == null) first = current
                        if (row["phase"] == s("step")) count++
                        val units = current.arrayAt("units").map { it.jsonObject }
                        for (u in units) {
                            if (u["alive"] == b(false)) observedDead += u.id("unitId")
                        }
                        units.firstOrNull { it["typeId"] == s("mechFactory") && it["ownerPlayerId"] == s("p1") }?.let { unit ->
                            if (factoryId == null) factoryId = unit.id("unitId") else assertEquals(factoryId, unit.id("unitId"))
                        }
                        units.firstOrNull { it["typeId"] == s("mechHeavyMissile") && it["ownerPlayerId"] == s("p1") }?.let { unit ->
                            if (heavyId == null) {
                                assertEquals(500.0, unit.objectAt("shield").number("current"))
                                assertEquals(0.0, unit.objectAt("shield").number("displayDamage"))
                                assertEquals(2500.0, unit.number("health"))
                            }
                            heavyId = unit.id("unitId")
                            assertEquals(500.0, unit.objectAt("shield").number("maximum"))
                            if (current.arrayAt("events").any { it.jsonObject["kind"] == s("shield-damaged") &&
                                    it.jsonObject["unitId"] == s(heavyId!!) } && row["phase"] == s("step")) shieldHits++
                            if (activeIntent == "stop-heavy" && row["phase"] == s("step"))
                                stopShields += unit.objectAt("shield").number("current").toFloat()
                            assertEquals(4, unit.objectAt("mechPose").arrayAt("legs").size)
                            assertEquals(setOf("smallLaser", "1", "2", "3"), current.arrayAt("weapons").map { it.jsonObject }
                                .filter { it["unitId"] == s(heavyId!!) }.map { it.text("weaponName") }.toSet())
                        }
                        for (event in current.arrayAt("projectileEvents").map { it.jsonObject }) {
                            if (event["kind"] != s("born") || event["sourceUnitId"] != heavyId?.let(::s)) continue
                            if (event["sourceWeaponName"] == s("smallLaser") && event["targetUnitId"] == s("b")) fired += "ground"
                            if (event["sourceWeaponName"] in setOf(s("2"), s("3")) && event["targetUnitId"] == s("c")) fired += "air"
                        }
                    }
                    s("action") -> actions += row
                    s("intent-start") -> activeIntent = row.text("intentId")
                    s("intent-end") -> sample?.let { stages[row.text("intentId")] = it }
                    else -> Unit
                }
            } }
            val initial = assertNotNull(first)
            assertEquals(16000L, initial.integer("balance"))
            assertEquals(listOf("builder"), initial.arrayAt("units").map { it.jsonObject }.filter { it["ownerPlayerId"] == s("p1") }.map { it.id("typeId") })
            assertEquals(steps, count)
            fun own(stage: String, type: String) = stages.getValue(stage).arrayAt("units").map { it.jsonObject }
                .single { it["ownerPlayerId"] == s("p1") && it["typeId"] == s(type) }
            assertEquals(15000L, stages.getValue("finish-t1").integer("balance"))
            assertEquals(1.0, own("finish-t1", "mechFactory").number("constructionProgress"))
            assertEquals(11000L, stages.getValue("finish-upgrade").integer("balance"))
            assertEquals(factoryId, own("finish-upgrade", "mechFactoryT2").id("unitId"))
            assertEquals(3100.0, own("finish-upgrade", "mechFactoryT2").number("maxHealth"))
            assertEquals(2500L, stages.getValue("leave-factory").integer("balance"))
            assertTrue(own("leave-factory", "mechHeavyMissile").objectAt("position").number("y") > 240.0)
            assertTrue(own("move-heavy", "mechHeavyMissile").objectAt("position").number("x") > 400.0)
            assertTrue(own("return-cliff", "mechHeavyMissile").objectAt("position").number("x") < 300.0)
            assertEquals(JsonNull, own("stop-heavy", "mechHeavyMissile")["moveTarget"])
            assertTrue(shieldHits > 0, "$format must archive actual shield damage from normal enemy weapons")
            assertTrue(stopShields.size > 1 && stopShields.first() < 500f)
            assertTrue(stopShields.last() > stopShields.first())
            for ((before, after) in stopShields.zipWithNext()) assertEquals(minOf(500f, before + .08f), after)
            for (type in listOf("BuildAction", "UpgradeAction", "ProduceAction", "MoveAction", "StopAction", "AttackAction"))
                assertTrue(actions.any { it["type"] == s(type) && it.objectAt("result")["accepted"] == b(true) }, "$format missing $type: $output")
            assertEquals(setOf("ground", "air"), fired)
            val final = assertNotNull(sample)
            val units = final.arrayAt("units").map { it.jsonObject }
            assertTrue(units.single { it["unitId"] == heavyId?.let(::s) }.required("alive").jsonPrimitive.boolean)
            for (id in listOf("b", "c")) {
                assertTrue(id in observedDead, "$format/$id must have died during combat: $output")
                val remaining = units.singleOrNull { it["unitId"] == s(id) }
                if (remaining != null) {
                    assertFalse(remaining.required("alive").jsonPrimitive.boolean, "$format/$id: $output")
                }
            }
            assertEquals(2500L, final.integer("balance"))
        }
    }

    // Merged from HeavyMechPublicScenarioTest
    private val root = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")

    @Test
    fun full_production_chain_contract_accepts_only_the_fixed_factory_conversion_before_reading_an_archive() {
        for (format in listOf("ini", "json", "hjson")) {
            val source = root.resolve("scenarios/heavy-mech-production-$format-chain.json")
            val contract = root.resolve("contracts/heavy-mech-production-$format-chain.json")
            val temporary = Files.createTempDirectory("heavy-long-contract-$format-")
            val missing = temporary.resolve("missing-archive")
            val acceptedInput = TraceFiles.compare(source, contract, missing)
            assertEquals(3, acceptedInput.exitCode, acceptedInput.document.toString())
            val original = readObject(contract)
            val conversion = original.arrayAt("convertedUnits").single().jsonObject
            val wrong = JsonObject(original + ("convertedUnits" to JsonArray(listOf(
                JsonObject(conversion + ("targetTypeId" to s("mechGun")))))))
            val bad = temporary.resolve("wrong-target.json")
            Files.writeString(bad, wrong.toString())
            assertEquals(64, TraceFiles.compare(source, bad, missing).exitCode,
                "An existing but unrelated unit cannot become the fixed T2 conversion")
        }
    }

    @Test
    fun all_five_images_including_the_independent_small_turret_require_declared_identities() {
        for (format in listOf("ini", "json", "hjson")) {
            val source = root.resolve("scenarios/heavy-mech-$format-short.json")
            val original = readObject(source)
            val content = original.objectAt("content")
            fun absolute(ref: JsonObject) = JsonObject(ref + ("path" to s(source.parent.resolve(ref.text("path")).normalize().toString())))
            val dependencies = content.arrayAt("dependencies").map { absolute(it.jsonObject) }
            val temporary = Files.createTempDirectory("heavy-input-identity-")
            for (name in listOf("body.png", "turret.png", "small_turret.png", "leg.png", "foot.png")) {
                val scenario = temporary.resolve("$name.json")
                Files.writeString(scenario, JsonObject(original + ("content" to obj(
                    "map" to absolute(content.objectAt("map")),
                    "unitVariants" to array(content.arrayAt("unitVariants").map { absolute(it.jsonObject) }),
                    "dependencies" to array(dependencies.filter { !it.text("path").replace('\\', '/').endsWith("/$name") })
                ))).toString())
                val output = temporary.resolve("$name-run")
                assertEquals(64, Runner.run(RunRequest(scenario, root.resolve("contracts/heavy-mech-$format-short.json"), output,
                    listOf("missing-heavy-$name"))).exitCode)
                assertTrue(readObject(output.resolve("comparison/result.json")).text("reason").contains("no declared identity"))
            }
        }
    }

    @Test
    fun three_format_real_loaders_archive_four_legs_and_keep_hidden_players_empty() {
        val formats = mutableListOf<List<JsonElement?>>()
        for (format in listOf("ini", "json", "hjson")) {
            val source = root.resolve("scenarios/heavy-mech-$format-short.json")
            val contract = root.resolve("contracts/heavy-mech-$format-short.json")
            val output = Files.createTempDirectory("heavy-public-$format-").resolve("run")
            assertEquals(0, Runner.run(RunRequest(source, contract, output, listOf("heavy-public"))).exitCode,
                Files.readString(output.resolve("comparison/result.json")))
            assertEquals(0, TraceFiles.compare(source, contract, output, output).exitCode)
            val samples = Files.readAllLines(output.resolve("reforge/raw.jsonl"))
                .map { json.parseToJsonElement(it).jsonObject }.filter { it["kind"] == s("observation") }
                .map { it.objectAt("observation") }
            assertEquals(13, samples.size)
            val poses = samples.map { it.arrayAt("units").single().jsonObject.objectAt("mechPose") }
            assertTrue(poses.all { it.arrayAt("legs").map { leg -> leg.jsonObject.integer("index") } == listOf(0L, 1L, 2L, 3L) })
            assertTrue(poses.drop(1).any { it.arrayAt("legs") != poses.first().arrayAt("legs") })
            for (sample in samples) {
                val players = sample.objectAt("players")
                assertEquals(sample.arrayAt("units").single().jsonObject["mechPose"],
                    players.objectAt("p1").arrayAt("units").single().jsonObject["mechPose"])
                assertTrue(players.objectAt("p2").arrayAt("units").isEmpty())
            }
            formats += poses
        }
        assertEquals(formats[0], formats[1])
        assertEquals(formats[0], formats[2])
    }

    @Test
    fun malformed_intermediate_host_and_player_four_leg_samples_invalidate_the_archive() {
        val source = root.resolve("scenarios/heavy-mech-ini-short.json")
        val contractPath = root.resolve("contracts/heavy-mech-ini-short.json")
        val output = Files.createTempDirectory("heavy-integrity-").resolve("run")
        assertEquals(0, Runner.run(RunRequest(source, contractPath, output, listOf("heavy-integrity"))).exitCode)
        val rows = Files.readAllLines(output.resolve("reforge/raw.jsonl")).map { json.parseToJsonElement(it).jsonObject }
        val variants = listOf("missing-pose", "null-pose", "two-legs", "extra-leg", "duplicate-index", "private-target",
            "missing-foot", "wrong-phase", "string-height", "nonfinite-height", "extra-vector-field", "missing-body-spin", "string-reverse")
        fun damage(unit: JsonObject, variant: String): JsonObject {
            if (variant == "missing-pose") return JsonObject(unit - "mechPose")
            if (variant == "null-pose") return JsonObject(unit + ("mechPose" to JsonNull))
            val pose = unit.objectAt("mechPose")
            val legs = pose.arrayAt("legs")
            val first = legs.first().jsonObject
            val changed = when (variant) {
                "two-legs" -> JsonObject(pose + ("legs" to array(legs.take(2))))
                "extra-leg" -> JsonObject(pose + ("legs" to array(legs + legs.last())))
                "duplicate-index" -> JsonObject(pose + ("legs" to array(listOf(legs.first(), legs.first()) + legs.drop(2))))
                "private-target" -> JsonObject(pose + ("predictedFootTarget" to obj("x" to n(1), "y" to n(2))))
                "missing-body-spin" -> JsonObject(pose - "angularVelocity")
                "string-reverse" -> JsonObject(pose + ("reversing" to s("false")))
                else -> {
                    val leg = when (variant) {
                        "missing-foot" -> JsonObject(first - "foot")
                        "wrong-phase" -> JsonObject(first + ("phase" to s("HOVERING")))
                        "string-height" -> JsonObject(first + ("height" to s("0.1")))
                        "nonfinite-height" -> JsonObject(first + ("height" to JsonPrimitive(Double.POSITIVE_INFINITY)))
                        else -> JsonObject(first + ("foot" to JsonObject(first.objectAt("foot") + ("private" to n(1)))))
                    }
                    JsonObject(pose + ("legs" to array(listOf(leg) + legs.drop(1))))
                }
            }
            return JsonObject(unit + ("mechPose" to changed))
        }
        val missed = mutableListOf<String>()
        for (view in listOf("host", "p1")) for (variant in variants) {
            var edited = false
            val damaged = rows.map { row ->
                if (row["kind"] != s("observation") || row["phase"] != s("after-advance") ||
                    row.objectAt("observation")["stepIndex"] != n(5)) row
                else {
                    edited = true
                    val observation = row.objectAt("observation")
                    val sample = if (view == "host") observation else observation.objectAt("players").objectAt(view)
                    val changed = JsonObject(sample + ("units" to array(sample.arrayAt("units").map { damage(it.jsonObject, variant) })))
                    JsonObject(row + ("observation" to if (view == "host") changed else JsonObject(observation +
                        ("players" to JsonObject(observation.objectAt("players") + (view to changed))))))
                }
            }
            assertTrue(edited)
            val result = TraceComparator.evaluate(readObject(source), readObject(contractPath), damaged)
            if (result.exitCode != 3) missed += "$view/$variant:${result.exitCode}"
        }
        assertEquals(emptyList(), missed)
    }

    // Merged from HeavyMechSessionRunnerTest
    @Test
    fun three_format_actual_sessions_publish_identical_four_leg_samples_and_real_small_laser_shots() {
        val root = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
        val temporary = Files.createTempDirectory("heavy-session-")
        val formats = mutableListOf<List<JsonElement?>>()
        for (format in listOf("ini", "json", "hjson")) {
            val output = temporary.resolve(format)
            PlatformSessionRunner.run(root.resolve("inputs/heavy-mech-production/$format"),
                root.resolve("platform/scenarios/heavy-mech-$format-session-short.json"), output)
            val rows = Files.readAllLines(output.resolve("client-diagnostic.jsonl")).map { json.parseToJsonElement(it).jsonObject }
            val samples = rows.filter { it["kind"] == s("observation") && it["phase"] == s("step") }
            assertEquals(220, samples.size)
            formats += samples.map { it["sample"] }
            val poses = samples.map { it.objectAt("sample").arrayAt("units")
                .single { it.jsonObject["unitId"] == s("a") }.jsonObject.objectAt("mechPose") }
            assertTrue(poses.all { it.arrayAt("legs").size == 4 })
            assertTrue(poses.take(20).any { pose -> pose.arrayAt("legs").any { it.jsonObject.number("height") > .1 } })
            val final = samples.last().objectAt("sample")
            val target = final.arrayAt("units").single { it.jsonObject["unitId"] == s("b") }.jsonObject
            assertTrue(target.objectAt("shield").number("current") < 500.0,
                "The normal heavy target now spends its shield before health")
            assertEquals(2500.0, target.number("health"))
            val births = samples.flatMap { it.objectAt("sample").arrayAt("projectileEvents") }.map { it.jsonObject }
                .filter { it["kind"] == s("born") && it["sourceUnitId"] == s("a") }
            assertTrue(births.any { it["sourceWeaponName"] == s("smallLaser") && it["targetUnitId"] == s("b") })
        }
        assertEquals(formats[0], formats[1], "All physical Session fields, not only the four-leg projection")
        assertEquals(formats[0], formats[2])
    }
}
