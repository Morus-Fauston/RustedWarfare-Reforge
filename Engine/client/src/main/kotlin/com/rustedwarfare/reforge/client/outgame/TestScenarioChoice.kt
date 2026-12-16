package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.utils.JsonReader
import com.badlogic.gdx.utils.JsonValue
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*

/** The public core scenario is also the menu/session seed. Expectations live in a separate contract. */
class TestScenarioChoice private constructor(val seed: Path, val root: Path, val id: String,
    val name: String, val content: ContentPackChoice, val scenario: Scenario,
    val cameraCues: List<OfflineCameraCue>,
    private val identities: Map<Path, String>,
    internal val isPackScene: Boolean = false) {
    fun verifyStable() {
        for ((path, expected) in identities) require(ordinaryHash(path) == expected) {
            "TEST_SCENE_CHANGED: $path: Check the scenario again after repairing its files"
        }
        content.revalidate()
    }

    companion object {
        internal fun fromPack(root: Path, choice: ContentPackChoice, scenario: Scenario) =
            TestScenarioChoice(choice.pack.manifest, root, scenario.scenarioId,
                choice.pack.id + " / " + choice.content.fingerprint.take(12), choice, scenario, emptyList(), emptyMap(), true)

        /** inputOverride is the bounded input snapshot made by the headless adapter. */
        fun open(path: Path, inputOverride: Path? = null): TestScenarioChoice {
            val seed = path.toAbsolutePath().normalize()
            val hash = ordinaryHash(seed)
            require(Files.size(seed) <= 2 * 1024 * 1024) { "TEST_SCENE_INVALID: Seed exceeds its input limit" }
            val document = JsonReader().parse(readUtf8Text(seed))
            require(document.getInt("schemaVersion") == 1 && document.getString("kind") == "scenario" &&
                document.get("testScene").getInt("formatVersion") == 1) { "TEST_SCENE_INVALID: Unsupported scenario seed" }
            verifyIntents(document)
            val prefix = document.getString("inputs").trimEnd('/') + "/"
            val root = (inputOverride ?: seed.parent.resolve(document.getString("inputs"))).toAbsolutePath().normalize()
            require(Files.isDirectory(root, NOFOLLOW_LINKS) && root.toRealPath() == root) { "TEST_SCENE_INVALID: Missing ordinary input root: $root" }
            fun file(name: String): Path {
                val relative = Paths.get(name)
                require(!relative.isAbsolute && relative.none { it.toString() == ".." } && name.isNotBlank()) { "TEST_SCENE_INVALID: Input path escapes the paired inputs" }
                return root.resolve(relative).normalize().also {
                    require(it.startsWith(root) && it.toRealPath() == it) { "TEST_SCENE_INVALID: Missing or linked paired file: $it" }
                }
            }
            val identities = linkedMapOf(seed to hash)
            for (entry in document.get("testScene").get("files")) {
                require(Regex("[a-f0-9]{64}").matches(entry.asString())) { "TEST_SCENE_INVALID: Invalid paired file hash" }
                identities[file(entry.name)] = entry.asString()
            }
            require(identities.size > 1) { "TEST_SCENE_INVALID: Empty paired inputs" }
            for ((p, expected) in identities) require(ordinaryHash(p) == expected) { "TEST_SCENE_CHANGED: Paired input differs: $p" }
            val declared = document.get("content")
            val references = listOf(declared.get("map")) + declared.get("unitVariants").toList() + declared.get("dependencies").toList()
            for (reference in references) {
                val name = reference.getString("path")
                require(name.startsWith(prefix)) { "TEST_SCENE_INVALID: Content does not use the paired input root" }
                require(identities[file(name.removePrefix(prefix))] == reference.getString("sha256")) { "TEST_SCENE_INVALID: Content and paired identity differ" }
            }
            fun <T> read(value: ContentResult<T>): T = when (value) {
                is ContentResult.Success -> value.value
                is ContentResult.Failure -> error("TEST_SCENE_INVALID: " + value.error.describe())
            }
            val selected = document.get("contentPack")
            val pack = read(ContentLoader.loadContentPack(file(selected.getString("directory"))))
            val choice = ContentPackChoice(pack, selected.getString("unitId"))
            require(choice.content.units.keys == declared.get("unitVariants").map { it.getString("id") }.toSet()) { "TEST_SCENE_INVALID: Map and content package do not match the scenario" }
            for (reference in declared.get("unitVariants")) {
                require(pack.unitFiles[reference.getString("id")] == file(reference.getString("path").removePrefix(prefix))) {
                    "TEST_SCENE_INVALID: Scenario unit entry differs from the paired content package"
                }
            }
            for (source in choice.content.sources) require(identities[source.path] == source.sha256) { "TEST_SCENE_INVALID: Content has an undeclared source: ${source.path}" }
            val map = read(ContentLoader.loadMap(file(declared.get("map").getString("path").removePrefix(prefix))))
            val coordinate = document.get("coordinateModel"); val time = document.get("timeModel"); val movement = document.get("movementContract")
            val players = document.get("players").map { Player(it.getString("playerId"), PlayerControl.valueOf(it.getString("control").uppercase()), it.getString("teamId", null)) }
            val units = document.get("units").map { UnitSpawn(it.getString("unitId"), it.getString("owner"), it.getString("type"),
                Position(it.get("position").getDouble("x"), it.get("position").getDouble("y")), it.getDouble("heading"), it.getDouble("height", 0.0)) }
            require(players.map { it.playerId }.distinct().size == players.size && units.map { it.unitId }.distinct().size == units.size &&
                units.all { unit -> unit.typeId in choice.content.units && players.any { it.playerId == unit.ownerPlayerId } }) { "TEST_SCENE_INVALID: Invalid starting units or owners" }
            val combat = document.get("combatContract")
            val scene = Scenario(document.getString("scenarioId"), map, choice.content.units, players, units,
                CoordinateModel(coordinate.getString("id"), coordinate.getString("space"), coordinate.getString("xAxis"), coordinate.getString("yAxis"),
                    coordinate.getString("origin"), coordinate.getString("unit"), coordinate.getString("valueType"), coordinate.getString("precision")),
                TimeModel(time.getString("id"), time.getString("deltaUnit"), time.getString("precision"), time.getString("stepRule")),
                MovementContract(movement.getDouble("pathPointRadius"), movement.getDouble("targetRadius")),
                combatContract = CombatContract(combat.getInt("worldSeed"), combat.getInt("initialFrameCounter"),
                    combat.get("unitObjectIds").associate { it.name to it.asLong() }, combat.getLong("nextObjectId")),
                economyContract = EconomyContract(document.get("economyContract").get("initialBalances").associate { it.name to it.asLong() }),
                maintenanceContract = readMaintenance(document, choice.content.units))
            val result = TestScenarioChoice(seed, root, scene.scenarioId, document.get("testScene").getString("displayName"),
                choice, scene, readCameraCues(document), identities)
            result.verifyStable()
            return result
        }

        private fun readCameraCues(document: JsonValue): List<OfflineCameraCue> {
            val list = document.get("offlineCamera") ?: return emptyList()
            require(list.isArray) { "TEST_SCENE_INVALID: offlineCamera must be an array" }
            return list.mapIndexed { index, entry ->
                val where = "TEST_SCENE_INVALID: offlineCamera[$index]"
                require(entry.isObject && entry.get("step")?.isLong == true && entry.get("player")?.isString == true &&
                    entry.get("motion")?.isString == true) { "$where requires a step, player and motion" }
                val step = entry.getLong("step")
                val player = entry.getString("player")
                fun center(): Position {
                    require(entry.get("x")?.isNumber == true && entry.get("y")?.isNumber == true) { "$where requires x and y" }
                    return Position(entry.getDouble("x"), entry.getDouble("y"))
                }
                val motion = when (entry.getString("motion")) {
                    "locate" -> OfflineCameraMotion.Locate(center())
                    "pan" -> {
                        val duration = entry.get("durationTicks")
                        require(duration?.isLong == true && duration.asLong() in 1..Int.MAX_VALUE.toLong()) {
                            "$where requires a positive durationTicks"
                        }
                        OfflineCameraMotion.Pan(center(), duration.asInt())
                    }
                    "follow" -> {
                        require(entry.get("unit")?.isString == true) { "$where requires a unit" }
                        OfflineCameraMotion.Follow(entry.getString("unit"))
                    }
                    else -> error("$where has an unknown motion")
                }
                OfflineCameraCue(step, player, motion)
            }
        }

        private fun readMaintenance(document: JsonValue, definitions: Map<String, UnitDefinition>): MaintenanceContract? {
            val contract = document.get("maintenanceContract") ?: return null
            val prices = contract.get("basePrices")
            require(contract.isObject && contract.size == 1 && prices?.isObject == true && prices.size > 0) {
                "TEST_SCENE_INVALID: maintenanceContract.basePrices must be a nonempty object"
            }
            val parsed = linkedMapOf<String, Long>()
            for (price in prices) {
                require(price.isLong && price.asLong() > 0 && price.name !in parsed) {
                    "TEST_SCENE_INVALID: maintenanceContract.basePrices.${price.name} must be a unique positive integer"
                }
                parsed[price.name] = price.asLong()
            }
            val expected = MaintenanceContract.requiredBuildingTypeIds(definitions)
            val different = (expected - parsed.keys) + (parsed.keys - expected)
            require(different.isEmpty()) {
                "TEST_SCENE_INVALID: maintenanceContract.basePrices.${different.first()} has no matching building price"
            }
            return MaintenanceContract(parsed)
        }

        private fun verifyIntents(document: JsonValue) {
            fun matching(value: Boolean) = require(value) { "TEST_SCENE_INTENT_MISMATCH: Client intentions and core actions must describe the same schedule" }
            val actions = document.get("actions").associateBy { it.getString("actionId") }
            val used = linkedSetOf<String>()
            val intents = document.get("intents").toList()
            matching(intents.isNotEmpty() && intents.map { it.getString("intentId") }.distinct().size == intents.size)
            var step = 0L
            for (intent in intents) {
                val kind = intent.getString("kind")
                if (kind != "select") {
                    val action = actions[intent.getString("coreActionId")]
                    matching(action != null)
                    requireNotNull(action)
                    matching(used.add(action.getString("actionId")) && action.getLong("atStep") == step &&
                        action.getString("kind") == kind && action.getString("actor") == intent.getString("actor", "p1"))
                    fun position() = intent.get("position")
                    when (kind) {
                        "load" -> matching(intent.getString("direction") in setOf("INTO", "UP") &&
                            intent.getString("direction") == action.getString("direction") &&
                            intent.getString("targetUnitId") == action.getString("targetUnitId"))
                        "unload" -> matching(intent.get("unloading")?.isBoolean == true && action.get("unloading")?.isBoolean == true &&
                            intent.getBoolean("unloading") == action.getBoolean("unloading"))
                        "submarine-depth" -> matching(intent.get("surface")?.isBoolean == true && action.get("surface")?.isBoolean == true &&
                            intent.getBoolean("surface") == action.getBoolean("surface"))
                        "move", "build" -> matching(position().getDouble("x") == action.get("target").getDouble("x") && position().getDouble("y") == action.get("target").getDouble("y"))
                        "attack" -> matching(intent.getString("targetUnitId") == action.getString("targetUnitId"))
                        "unit-action" -> {
                            matching(intent.getString("actionName") == action.getString("actionName") &&
                                action.get("cancelQueued").isBoolean &&
                                intent.getBoolean("cancelQueued", false) == action.getBoolean("cancelQueued"))
                            val first = intent.get("target"); val second = action.get("target")
                            matching(first == null && second == null || first != null && second != null &&
                                first.getDouble("x") == second.getDouble("x") && first.getDouble("y") == second.getDouble("y"))
                        }
                    }
                    when (kind) {
                        "build" -> matching(intent.getString("typeId") == action.getString("buildingTypeId"))
                        "produce" -> matching(intent.getString("typeId") == action.getString("productionTypeId"))
                        "upgrade" -> matching(intent.getString("upgradeId") == action.getString("upgradeId"))
                        "move", "attack", "stop", "submarine-depth", "load", "unload", "unit-action" -> Unit
                        else -> matching(false)
                    }
                }
                val wait = intent.getLong("waitSteps", 0L)
                matching(wait in 0..600)
                step += wait
            }
            matching(used == actions.keys && step == document.get("termination").get("steps").size.toLong())
        }

        private fun ordinaryHash(path: Path): String {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path) { "TEST_SCENE_INVALID: Missing or linked scenario file: $path" }
            return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)).joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}
