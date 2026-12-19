package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.*

/** Collection-only fixture. Keep select + move together at step zero and the rejected foreign stop at one. */
internal fun recordChain(): Path {
    val root = ScenarioMatrix.root
    val source = ScenarioMatrix.input(root.resolve("scenarios/select-move-stop.json"))
    val original = readObject(source)
    val content = original.objectAt("content")
    fun bind(value: JsonObject): JsonObject {
        val file = ScenarioMatrix.input(source.parent.resolve(value.text("path")))
        check(sha256(file) == value.text("sha256"))
        return JsonObject(value + ("path" to s(file.toString())))
    }
    val inputs = JsonObject(content + mapOf(
        "map" to bind(content.objectAt("map")),
        "unitVariant" to bind(content.objectAt("unitVariant")),
        "dependencies" to array(content.arrayAt("dependencies").map { bind(it.jsonObject) }),
    ))
    val steps = mapOf("select-1" to 0, "move-1" to 0, "foreign-stop" to 1, "stop-1" to 3)
    val actions = original.objects("actions").map {
        JsonObject(it + ("atStep" to n(steps.getValue(it.text("actionId")))))
    }
    val id = "tool.record-chain.v1"
    val scenario = JsonObject(original + mapOf("scenarioId" to s(id), "content" to inputs, "actions" to array(actions)))
    val template = readObject(ScenarioMatrix.input(root.resolve("contracts/select-move-stop.json")))
    val contract = JsonObject(template + mapOf(
        "contractId" to s("$id.contract"), "scenarioIds" to array(listOf(s(id))), "rules" to JsonArray(emptyList()),
        "approval" to obj("status" to s("tool-fixture-only"), "source" to s("record-chain")),
        "exclusions" to array(listOf("original-compatibility", "formal-regression-suite", "rule-evaluation").map(::s)),
    ))
    val dir = Files.createTempDirectory("record-chain-")
    Files.writeString(dir.resolve("contract.json"), contract.toString())
    return Files.writeString(dir.resolve("scenario.json"), scenario.toString())
}
