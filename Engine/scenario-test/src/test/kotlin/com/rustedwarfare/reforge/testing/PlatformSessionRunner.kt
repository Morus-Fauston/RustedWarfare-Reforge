package com.rustedwarfare.reforge.testing

import java.nio.file.Path
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.session.ControlledScenario
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.session.SandboxLoader
import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.session.LoadedSandbox
import com.rustedwarfare.reforge.client.render.SandboxRenderResources
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.audio.SoundPlayback
import com.rustedwarfare.reforge.client.audio.PlaybackSound
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.SandboxInitialState
import com.rustedwarfare.reforge.pc.PcResourceImagePreparation
import kotlinx.serialization.json.*

/** Executes client intentions; it never edits simulation state or expected values. */
object PlatformSessionRunner {
    /** Explicit long-term diagnostic format tests only. The matrix always supplies an in-memory sink. */
    fun run(inputs: Path, plan: Path, output: Path, loadTimeoutSeconds: Int = 30) {
        val validated = validate(plan, loadTimeoutSeconds)
        Files.createDirectory(output)
        var sequence = 0L
        Files.newBufferedWriter(output.resolve("client-diagnostic.jsonl"), CREATE_NEW).use { writer ->
            val evidence = ClientEvidence { kind, values ->
                // This adapter executes one freshly loaded world per invocation.
                // Label every record so readers can reject stale rows even if worldId text is reused.
                val row = obj("sequence" to n(sequence++), "kind" to s(kind), "generation" to n(1))
                writer.write(JsonObject(row + values.mapValues { encode(it.value) }).toString())
                writer.newLine()
                if (kind != "observation") writer.flush()
            }
            execute(inputs, plan, output, evidence, loadTimeoutSeconds, validated)
        }
    }

    fun run(inputs: Path, plan: Path, output: Path, evidence: ClientEvidence, loadTimeoutSeconds: Int = 30) {
        execute(inputs, plan, output, evidence, loadTimeoutSeconds, validate(plan, loadTimeoutSeconds))
    }

    private data class SessionPlan(val document: JsonObject, val intents: List<JsonObject>, val deployment: Boolean)

    private fun validate(plan: Path, loadTimeoutSeconds: Int): SessionPlan {
        require(loadTimeoutSeconds in 1..600) { "Load timeout must be bounded to 1..600 seconds" }
        val document = readObject(plan)
        require(document.integer("schemaVersion") == 1L) { "Unsupported platform plan version" }
        val intents = document.arrayAt("intents").map { it.jsonObject }
        require(intents.isNotEmpty() && intents.map { it.id("intentId") }.distinct().size == intents.size) { "Empty or duplicate intent IDs" }
        val deployment = document["deploymentEnabled"]?.let {
            if (it !in setOf(b(true), b(false))) throw InputError("Expected deploymentEnabled boolean")
            it == b(true)
        } ?: false
        if (!deployment && intents.any { it.text("kind") in setOf("deploy", "deploy-projectiles") || "unitAlias" in it })
            throw InputError("Explicit offline deployment is required for deployment or alias intents")
        if (deployment && intents.any { "unitAlias" in it && (it.text("kind") != "select" || "position" in it) })
            throw InputError("Select using either an alias or map position")
        return SessionPlan(document, intents, deployment)
    }

    private fun execute(
        inputs: Path, plan: Path, output: Path, evidence: ClientEvidence, loadTimeoutSeconds: Int, validated: SessionPlan,
    ) {
        val (document, intents, deployment) = validated
        run {
            val loaded = loadScenario(inputs, document, evidence, output, loadTimeoutSeconds, plan)
            SandboxSession(loaded.scenario, evidence, SandboxOptions(deploymentEnabled = deployment)).use { session ->
                val projection = MapProjection(loaded.scenario.map.widthTiles.toDouble() * loaded.scenario.map.tileWidth,
                    loaded.scenario.map.heightTiles.toDouble() * loaded.scenario.map.tileHeight)
                val listener = SoundPlayback.listener(projection)
                val player = loaded.visuals?.resolvedSounds?.let { sounds ->
                    evidence.record("sound-backend-ready") { mapOf("backend" to "device-free") }
                    SoundPlayback(session.consumeSounds(listener), sounds, PlaybackSoundFactory {
                        object : PlaybackSound {
                            private var voice = 0L
                            override fun play(volume: Float, pitch: Float): Long = ++voice
                            override fun stop() {}
                            override fun close() {}
                        }
                    }, evidence)
                }
                player.use {
                val aliases = mutableMapOf<String, String>()
                val projectileAliases = mutableMapOf<String, Long>()
                fun tick(beginFrame: Boolean) {
                    if (beginFrame) player?.beginFrame()
                    session.tick()
                    player?.consume(session.consumeSounds(listener))
                }
                for (intent in intents) {
                    evidence.record("intent-start") { mapOf("intentId" to intent.id("intentId")) }
                    when (intent.text("kind")) {
                        "select" -> {
                            if ("unitAlias" in intent) {
                                val unit = aliases[intent.id("unitAlias")] ?: throw InputError("Unknown deployment alias")
                                if (!session.selectDeployedUnit(unit)) throw InputError("Deployment alias is not selectable by p1")
                            } else {
                                val position = intent.objectAt("position")
                                session.select(Position(position.number("x"), position.number("y")))
                            }
                        }
                        "deploy" -> deploy(intent, session, aliases) { tick(session.nextStep % 8 == 0L) }
                        "deploy-projectiles" -> {
                            val fields = setOf("intentId", "kind", "entries", "waitSteps")
                            val atStep = when (intent.keys) {
                                fields + "atStep" -> {
                                    val fixed = intent.integer("atStep")
                                    if (fixed < session.nextStep || fixed - session.nextStep > 600)
                                        throw InputError("Projectile deployment step is past or outside its bound")
                                    while (session.nextStep < fixed) tick(session.nextStep % 8 == 0L)
                                    fixed
                                }
                                fields + setOf("afterEvent", "maxWaitSteps") -> {
                                    val trigger = intent.objectAt("afterEvent")
                                    if (trigger.keys != setOf("kind", "unitId") || trigger.text("kind") != "unit-action-completed")
                                        throw InputError("Expected a unit-action-completed trigger")
                                    val unit = trigger.id("unitId")
                                    val limit = intent.integer("maxWaitSteps")
                                    if (limit !in 1..600) throw InputError("Projectile trigger wait must be bounded")
                                    var remaining = limit
                                    fun ready() = session.observation.events.any { it.kind == "unit-action-completed" && it.unitId == unit }
                                    while (!ready() && remaining-- > 0) tick(session.nextStep % 8 == 0L)
                                    if (!ready()) throw InputError("Projectile deployment trigger did not arrive")
                                    session.nextStep
                                }
                                else -> throw InputError("Expected projectile entries and one bounded trigger")
                            }
                            val entries = intent.arrayAt("entries").map { item ->
                                val entry = item.jsonObject
                                val fields = setOf("alias", "sourceUnitId", "targetUnitId")
                                if (entry.keys != fields && entry.keys != fields + "weapon")
                                    throw InputError("Unexpected projectile entry fields")
                                val alias = entry.id("alias")
                                if (alias in projectileAliases) throw InputError("Projectile alias is already bound: $alias")
                                SandboxCommand.ProjectileDeployment(alias,
                                    entry.id("sourceUnitId"), entry.id("targetUnitId"),
                                    if ("weapon" in entry) entry.id("weapon") else null)
                            }
                            val queued = session.submitSandboxProjectiles(SandboxCommand.ProjectileBatch(entries))
                            if (queued.status != SandboxCommandStatus.QUEUED)
                                throw InputError("Projectile deployment rejected: ${queued.code}")
                            tick(session.nextStep % 8 == 0L)
                            val applied = checkNotNull(session.lastSandboxReceipt)
                            if (applied.sequence != queued.sequence || applied.stepIndex != atStep || applied.status != SandboxCommandStatus.APPLIED)
                                throw InputError("Projectile deployment failed at entry ${applied.failedEntry}: ${applied.code}")
                            projectileAliases.putAll(applied.projectileIds)
                        }
                        "projectile-alias" -> {
                            if (intent.keys != setOf("intentId", "kind", "alias"))
                                throw InputError("Expected a bound projectile alias")
                            val alias = intent.id("alias")
                            val objectId = projectileAliases[alias] ?: throw InputError("Unknown projectile alias: $alias")
                            evidence.record("sandbox-projectile-reference") { mapOf("alias" to alias, "objectId" to objectId) }
                        }
                        "produce" -> session.produce(intent.id("typeId"))
                        "cancelProduction" -> session.cancelProduction(intent.id("typeId"))
                        "move" -> session.move(intent.objectAt("position").let { Position(it.number("x"), it.number("y")) })
                        "stop" -> session.stop()
                        "unit-action" -> {
                            val parsed = parseOpenUnitActionIntent(
                                intent = intent,
                                isTestScene = "testScene" in document,
                                liveGroundTargeted = session.actionMenu.isGroundTargetedUnitAction(
                                    (intent["actionName"] as? JsonPrimitive)?.content,
                                ),
                            )
                            session.unitAction(parsed.actionName, parsed.cancelQueued, parsed.target)
                        }
                        "load" -> session.command(intent.objectAt("position").let { Position(it.number("x"), it.number("y")) })
                        "unload" -> {
                            if (intent.required("unloading") !in setOf(b(true), b(false))) throw InputError("Expected unload boolean")
                            session.unload(intent.required("unloading").jsonPrimitive.boolean)
                        }
                        "submarine-depth" -> {
                            if (intent.required("surface") !in setOf(b(true), b(false))) throw InputError("Expected submarine surface boolean")
                            session.submarineDepth(intent.required("surface").jsonPrimitive.boolean)
                        }
                        "amphibious-flight" -> {
                            if (intent.required("flying") !in setOf(b(true), b(false))) throw InputError("Expected amphibious flying boolean")
                            session.amphibiousFlight(intent.required("flying").jsonPrimitive.boolean)
                        }
                        "attack" -> session.command(intent.objectAt("position").let { Position(it.number("x"), it.number("y")) })
                        "build" -> session.build(intent.id("typeId"),
                            intent.objectAt("position").let { Position(it.number("x"), it.number("y")) })
                        "upgrade" -> session.upgrade(intent.id("upgradeId"))
                        "cancelUpgrade" -> session.cancelUpgrade(intent.id("upgradeId"))
                        "reclaim", "repair" -> {
                            val repair = intent.text("kind") == "repair"
                            val target = if ("targetUnitId" in intent) intent.id("targetUnitId") else {
                                val point = intent.objectAt("position").let { Position(it.number("x"), it.number("y")) }
                                (if (repair) session.repairTargetAt(point) else session.reclaimTargetAt(point)) ?: ""
                            }
                            if (repair) session.repair(target) else session.reclaim(target)
                        }
                        else -> throw InputError("Unsupported platform intent: ${intent.text("kind")}")
                    }
                    val waitSteps = if ("waitSteps" in intent) intent.integer("waitSteps") else 0L
                    require(waitSteps in 0..600) { "Client intent wait must be bounded to 600 steps" }
                    repeat(waitSteps.toInt()) { index -> tick(index % 8 == 0) }
                    evidence.record("intent-end") { mapOf("intentId" to intent.id("intentId")) }
                }
                }
            }
        }
    }

    private fun deploy(intent: JsonObject, session: SandboxSession, aliases: MutableMap<String, String>, tick: () -> Unit) {
        val members = setOf("intentId", "kind", "entries")
        val trigger = when (intent.keys) {
            members + "atStep" -> {
                val atStep = intent.integer("atStep")
                if (atStep < session.nextStep || atStep - session.nextStep > 600L)
                    throw InputError("Deployment step is past or outside its bound")
                while (session.nextStep < atStep) tick()
                atStep
            }
            members + setOf("afterEvent", "maxWaitSteps") -> {
                val afterEvent = intent.objectAt("afterEvent")
                if (afterEvent.keys !in setOf(setOf("kind"), setOf("kind", "unitAlias")))
                    throw InputError("Expected event kind and optional deployment alias")
                val event = afterEvent.id("kind")
                val unitId = afterEvent["unitAlias"]?.let {
                    aliases[afterEvent.id("unitAlias")] ?: throw InputError("Unknown event deployment alias")
                }
                val budget = intent.integer("maxWaitSteps")
                if (budget !in 1..600L) throw InputError("Event wait must be bounded to 1..600 steps")
                fun triggered() = session.observation.events.any { it.kind == event && (unitId == null || it.unitId == unitId) }
                var used = 0L
                while (!triggered() && used < budget) {
                    tick()
                    used++
                }
                if (!triggered()) throw InputError("Deployment event did not arrive within $budget steps")
                session.nextStep
            }
            else -> throw InputError("Expected one bounded deployment trigger")
        }
        val entries = intent.arrayAt("entries").map { item ->
            val entry = item.jsonObject
            val required = setOf("alias", "typeId", "x", "y", "owner")
            if (!entry.keys.containsAll(required) || (entry.keys - required).any { it !in setOf("heading", "state") })
                throw InputError("Unexpected deployment entry fields")
            val alias = entry.id("alias")
            if (alias in aliases) throw InputError("Deployment alias has already been bound: $alias")
            val state = when (entry["state"]?.let { entry.text("state") }) {
                null, "ready" -> SandboxInitialState.READY
                "damaged" -> SandboxInitialState.DAMAGED
                else -> throw InputError("Unexpected deployment state")
            }
            SandboxCommand.Deployment(alias, SandboxCommand.Spawn(entry.id("typeId"),
                Position(entry.number("x"), entry.number("y")), entry.id("owner"),
                if ("heading" in entry) entry.number("heading") else 0.0, state))
        }
        val queued = session.submitSandboxBatch(SandboxCommand.SpawnBatch(entries))
        if (queued.status != SandboxCommandStatus.QUEUED)
            throw InputError("Deployment rejected at entry ${queued.failedEntry}: ${queued.code}")
        tick()
        val applied = checkNotNull(session.lastSandboxReceipt)
        if (applied.sequence != queued.sequence || applied.stepIndex != trigger || applied.status != SandboxCommandStatus.APPLIED)
            throw InputError("Deployment failed at step $trigger, entry ${applied.failedEntry}: ${applied.code}")
        aliases.putAll(applied.generated)
    }

    private fun loadScenario(inputs: Path, document: JsonObject, evidence: ClientEvidence, output: Path, loadTimeoutSeconds: Int, seed: Path): LoadedSandbox {
        val imageDirectories = if ("resourcePacks" in document) {
            val images = document.objectAt("resourcePacks")
            if (images.keys != setOf("directories")) throw InputError("Expected resourcePacks directories only")
            val names = images.arrayAt("directories").map { item ->
                val name = item as? JsonPrimitive
                if (name == null || !name.isString || name.content.isBlank()) throw InputError("Expected local image package directory text")
                name.content
            }
            if (names.isEmpty()) throw InputError("Expected at least one image package directory")
            val root = inputs.toAbsolutePath().normalize()
            names.map { name ->
                val path = Path.of(name)
                if (path.isAbsolute || path.any { it.toString() == ".." }) throw InputError("Image package must stay inside input snapshot")
                val directory = root.resolve(path).normalize()
                if (!directory.startsWith(root) || !directory.toRealPath().startsWith(root.toRealPath()))
                    throw InputError("Image package escapes input snapshot")
                directory
            }
        } else null
        val testScenario = if ("testScene" in document) com.rustedwarfare.reforge.client.outgame.TestScenarioChoice.open(seed, inputs) else null
        if (testScenario == null && "contentPack" !in document && imageDirectories == null) {
            val scenario = ControlledScenario.load(inputs)
            return LoadedSandbox(scenario, null, SandboxRenderResources.from(scenario))
        }
        val contentChoice = testScenario?.content ?: if ("contentPack" in document) loadContentChoice(inputs, document) else null
        return SandboxLoader().use { loader ->
            val prepare = imageDirectories?.let { directories -> { PcResourceImagePreparation.prepare(directories, output.resolve("resource-cache"), contentChoice) } }
            if (testScenario != null) loader.requestTestScenario(testScenario, prepare)
            else if (contentChoice == null) loader.request(inputs, prepare) else loader.requestPack(inputs, contentChoice, prepare)
            val deadline = System.nanoTime() + loadTimeoutSeconds * 1_000_000_000L
            while (System.nanoTime() < deadline) {
                loader.pollPrepared()?.let { result ->
                    val loaded = result.getOrThrow()
                    if (testScenario != null) ScenarioDeclaration.verifyTransportTypes(document, loaded.scenario.unitDefinitions)
                    evidence.recordLoadReady(1L, loaded)
                    loaded.visuals?.let { evidence.recordVisualAssetsReady(it, 1L) }
                    loaded.contentPack?.let { current ->
                        evidence.record("content-pack-ready") {
                            mapOf(
                                "id" to current.pack.id,
                                "unitId" to current.unitId,
                                "packageIds" to current.content.packages.map { it.id },
                                "effectiveSources" to current.content.provenance.mapValues { (_, origin) ->
                                    mapOf(
                                        "packageId" to origin.packageId,
                                        "entryPath" to origin.entryPath.toString(),
                                        "replacedPackageIds" to origin.replacedPackageIds,
                                    )
                                },
                                "sources" to loaded.contentSources.map {
                                    mapOf("path" to it.path.toString(), "bytes" to it.bytes, "sha256" to it.sha256)
                                },
                            )
                        }
                    }
                    return@use loaded
                }
                Thread.sleep(5)
            }
            throw InputError("Package sandbox did not load within $loadTimeoutSeconds seconds")
        }
    }

    private fun loadContentChoice(inputs: Path, document: JsonObject): ContentPackChoice {
        val selection = document.objectAt("contentPack")
        val names = when (selection.keys) {
            setOf("directory", "unitId") -> listOf(selection.text("directory"))
            setOf("directories", "unitId") -> selection.arrayAt("directories").map { value ->
                val text = value as? JsonPrimitive
                if (text == null || !text.isString || text.content.isBlank()) throw InputError("Expected local package directory text")
                text.content
            }
            else -> throw InputError("Expected contentPack directory or directories, and unitId")
        }
        val root = inputs.toAbsolutePath().normalize()
        val directories = names.map { name ->
            val relative = Path.of(name)
            if (relative.isAbsolute || relative.any { it.toString() == ".." }) throw InputError("Package directory must stay inside input snapshot")
            val directory = root.resolve(relative).normalize()
            if (!directory.startsWith(root) || !directory.toRealPath().startsWith(root.toRealPath()))
                throw InputError("Package directory escapes input snapshot")
            directory
        }
        val content = when (val result = ContentLoader.loadContentPacks(directories)) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> throw InputError(result.error.describe())
        }
        return ContentPackChoice(content, selection.text("unitId"))
    }

    internal data class ParsedUnitActionIntent(
        val actionName: String,
        val cancelQueued: Boolean,
        val target: Position?,
    )

    private val OPEN_ACTION_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9._:-]*$")
    private val KNOWN_CORE_TARGETED_UNIT_ACTIONS = setOf("launchNuke", "launchScoutBot", "blink", "setRally")
    private val KNOWN_CORE_NON_TARGETED_UNIT_ACTIONS = setOf(
        "buildNuke", "buildAntiNuke", "afterBurn", "cancelBurn", "deploy", "undeploy", "surface", "dive", "addBlink",
        "buildGun", "buildSmallLaser", "buildAntiair", "buildLightning", "buildArtillery", "buildFabricator",
        "buildShieldGen", "buildSpeed", "upgradeT2", "upgradeFlak", "buildLaserdefense", "buildAntinuke",
        "buildBlink", "reclaim", "selectSlotBuild", "cancel", "isEnabled", "isDisabled",
    )
    private val KNOWN_CORE_NON_CANCELLABLE_UNIT_ACTIONS = setOf(
        "afterBurn", "cancelBurn", "deploy", "undeploy", "surface", "dive",
        "selectSlotBuild", "cancel", "isEnabled", "isDisabled",
    )
    private val SELECT_SLOT_REGEX = Regex("^selectSlot[1-6]$")

    internal fun parseOpenUnitActionIntent(
        intent: JsonObject,
        isTestScene: Boolean,
        liveGroundTargeted: Boolean? = null,
    ): ParsedUnitActionIntent {
        val name = intent.id("actionName")
        if (!OPEN_ACTION_NAME_REGEX.matches(name)) {
            throw InputError("Invalid unit action identifier: $name")
        }
        val cancel = intent["cancelQueued"]?.let { value ->
            val prim = value as? JsonPrimitive
            if (prim == null || prim.isString || prim.booleanOrNull == null) {
                throw InputError("Expected action cancellation boolean")
            }
            prim.boolean
        } ?: false

        val requiredBaseKeys = setOf("intentId", "kind", "actionName", "waitSteps") +
            (if (isTestScene) setOf("coreActionId") else emptySet())
        if (!intent.keys.containsAll(requiredBaseKeys)) {
            throw InputError("Expected a finite normal unit action and explicit waitSteps")
        }
        if (isTestScene) intent.id("coreActionId")
        val extraKeys = intent.keys - requiredBaseKeys
        if (extraKeys.any { it !in setOf("cancelQueued", "target") }) {
            throw InputError("Expected a finite normal unit action and explicit waitSteps")
        }
        if (cancel && "target" in intent) {
            throw InputError("Expected a finite normal unit action and explicit waitSteps")
        }
        if ("cancelQueued" in intent && (name in KNOWN_CORE_NON_CANCELLABLE_UNIT_ACTIONS || SELECT_SLOT_REGEX.matches(name))) {
            throw InputError("Expected a finite normal unit action and explicit waitSteps")
        }

        val requiresTarget = liveGroundTargeted ?: (name in KNOWN_CORE_TARGETED_UNIT_ACTIONS)
        val forbidsTarget = (liveGroundTargeted == false) || (name in KNOWN_CORE_NON_TARGETED_UNIT_ACTIONS || SELECT_SLOT_REGEX.matches(name))
        if (requiresTarget && !cancel && "target" !in intent) {
            throw InputError("Expected a finite normal unit action and explicit waitSteps")
        }
        if (forbidsTarget && "target" in intent) {
            throw InputError("Expected a finite normal unit action and explicit waitSteps")
        }

        val point = intent["target"]?.let { rawTarget ->
            val targetObj = rawTarget as? JsonObject ?: throw InputError("Expected finite ground point")
            if (targetObj.keys != setOf("x", "y")) throw InputError("Expected finite ground point")
            Position(targetObj.number("x"), targetObj.number("y"))
        }
        return ParsedUnitActionIntent(name, cancel, point)
    }

    internal fun encode(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> s(value)
        is Boolean -> b(value)
        is Number -> n(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (key, item) -> (key as String) to encode(item) })
        is Iterable<*> -> array(value.map(::encode))
        else -> throw CaptureError("Unsupported client evidence value: ${value.javaClass.name}")
    }
}
