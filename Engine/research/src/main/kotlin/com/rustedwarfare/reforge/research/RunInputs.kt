package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.content.FactoryExitProfile
import com.rustedwarfare.reforge.core.content.MaintenanceProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.FlowCostModulator
import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.JarFile
import org.hjson.JsonArray
import org.hjson.JsonObject
import org.hjson.JsonValue

/** Supplied by the loader, in request order and in actual dependency/override order respectively.
 * A preconstructed scenario alone cannot reconstruct either. Null denotes missing provenance.
 */
data class RunProvenance(
    val requestedSelection: List<String>? = null,
    val resolvedLayers: List<String>? = null,
    val policyParameters: Map<String, String>? = null,
)

internal fun sha256(text: String): String = ResearchStateHash.digestHex(
    MessageDigest.getInstance("SHA-256").apply { update(text.toByteArray()) },
)

/** Canonical form for immutable core input records only. Never traverse a live world or a callback.
 * Include the concrete type and sorted final fields. Exclude lazy delegates, mutable caches and
 * absolute resource locations. Longs and floating point use strings to survive JSON readers.
 */
internal object InputCodec {
    private val fields = object : ClassValue<List<java.lang.reflect.Field>>() {
        override fun computeValue(type: Class<*>): List<java.lang.reflect.Field> {
            require(type.name.startsWith("com.rustedwarfare.reforge.core.")) { "Unsupported input: " + type.name }
            return type.declaredFields.filter {
                Modifier.isFinal(it.modifiers) && !Modifier.isStatic(it.modifiers) && !it.isSynthetic &&
                    !it.name.endsWith("\$delegate")
            }.sortedBy { it.name }.onEach { it.isAccessible = true }
        }
    }

    fun value(input: Any?): JsonValue = when (input) {
        null -> JsonValue.NULL
        is String -> JsonValue.valueOf(input)
        is Boolean -> JsonValue.valueOf(input)
        is Int -> JsonValue.valueOf(input)
        is Double -> JsonValue.valueOf(java.lang.Double.toHexString(input))
        is Float -> JsonValue.valueOf(java.lang.Float.toHexString(input))
        is Number, is Char -> JsonValue.valueOf(input.toString())
        is Enum<*> -> JsonValue.valueOf(input.name)
        is WorldHandle -> JsonValue.valueOf(input.id)
        is Path -> JsonValue.valueOf(input.fileName.toString())
        is Map<*, *> -> JsonObject().apply {
            input.entries.sortedBy { it.key.toString() }.forEach { add(it.key.toString(), value(it.value)) }
        }
        is Pair<*, *> -> JsonArray().add(value(input.first)).add(value(input.second))
        is Set<*> -> JsonArray().apply { input.map { value(it) }.sortedBy { it.toString() }.forEach { add(it) } }
        is Iterable<*> -> JsonArray().apply { input.forEach { add(value(it)) } }
        else -> if (input.javaClass.isArray) {
            JsonArray().apply {
                repeat(java.lang.reflect.Array.getLength(input)) { add(value(java.lang.reflect.Array.get(input, it))) }
            }
        } else {
            JsonObject().apply {
                add("@type", input.javaClass.name)
                for (field in fields.get(input.javaClass)) add(field.name, value(field.get(input)))
            }
        }
    }

    fun definitions(defs: Map<String, UnitDefinition>) = JsonObject().apply {
        for ((id, definition) in defs.toSortedMap()) add(id, sha256(value(definition).toString()))
    }

    /** Inputs to the construction distance check. Turning and actual working remain separate observations. */
    fun workProfiles(defs: Map<String, UnitDefinition>) = JsonObject().apply {
        for ((id, def) in defs.toSortedMap()) {
            val water = def.production?.exitProfile == FactoryExitProfile.NATIVE_SEA ||
                (def.building != null && def.foundationMovementType == MovementType.WATER)
            add(id, JsonObject().add("building", def.building != null).add("water", water)
                .add("nativeBay", def.maintenance == MaintenanceProfile.NATIVE_REPAIR_BAY)
                .add("range", value(def.builder?.range)).add("bonus", value(def.builder?.buildingRangeBonus)))
        }
    }

    fun scene(s: Scenario): JsonObject = JsonObject().apply {
        add("scenarioId", s.scenarioId)
        add("coordinates", value(s.coordinateModel))
        add("time", value(s.timeModel))
        add("movement", value(s.movementContract))
        add("vision", value(s.automaticVision))
        add("combat", value(s.combatContract))
        add("economy", value(s.economyContract))
        add("maintenance", value(s.maintenanceContract))
        add("nukesEnabled", s.nukesEnabled)
        add("matchRules", value(s.matchRulesContract))
        add("map", terrain(s))
        add("players", value(s.players))
        add("units", value(s.units))
    }

    private fun terrain(s: Scenario): JsonObject = with(s.map) {
        val grid = JsonObject().add("width", widthTiles).add("height", heightTiles)
            .add("tileWidth", tileWidth).add("tileHeight", tileHeight)
        val digest = MessageDigest.getInstance("SHA-256")
        for (gid in groundGids) {
            for (shift in 0..24 step 8) digest.update((gid ushr shift).toByte())
        }
        grid.add("groundGids", ResearchStateHash.digestHex(digest))
        fun cells(key: String, blocked: (Int, Int) -> Boolean) {
            for (y in 0 until heightTiles) for (x in 0 until widthTiles) {
                digest.update(if (blocked(x, y)) 1.toByte() else 0.toByte())
            }
            grid.add(key, ResearchStateHash.digestHex(digest))
        }
        for (type in MovementType.entries) cells("blockingFor." + type.name, blockingFor(type)::isBlocked)
        cells("building", ::isBuildingBlocked)
        cells("water", ::isWater)
        cells("liquid", ::isLiquid)
        cells("cliff", ::isCliff)
        cells("resources", ::isResourcePool)
        grid.add("strategicAiDisabled", isStrategicAiDisabled)
    }
}

/** Digest the actual class files, independently of checkout path, ZIP order and archive dates. */
internal object BuildIdentity {
    val core by lazy { classes(SimulationContext::class.java) }
    val research by lazy { classes(BuildIdentity::class.java) }

    private fun classes(anchor: Class<*>): String {
        val path = Path.of(anchor.protectionDomain.codeSource.location.toURI())
        val md = MessageDigest.getInstance("SHA-256")
        fun add(name: String, bytes: ByteArray) {
            md.update(name.toByteArray())
            md.update(0.toByte())
            md.update(MessageDigest.getInstance("SHA-256").digest(bytes))
        }
        if (Files.isDirectory(path)) {
            Files.walk(path).use { paths ->
                paths.filter { it.toString().endsWith(".class") }
                    .map { path.relativize(it).toString().replace('\\', '/') }.sorted()
                    .forEach { add(it, Files.readAllBytes(path.resolve(it))) }
            }
        } else {
            JarFile(path.toFile()).use { jar ->
                jar.entries().asSequence().filter { it.name.endsWith(".class") }.sortedBy { it.name }
                    .forEach { entry -> add(entry.name, jar.getInputStream(entry).use { it.readBytes() }) }
            }
        }
        return ResearchStateHash.digestHex(md)
    }
}

internal class RunInputs(
    spec: KinematicsExperimentSpec,
    scenario: Scenario,
    ctx: SimulationContext,
    gitSha: String,
    match: Int,
    seed: Int,
    priorWarmup: String,
    trace: Boolean = false,
) {
    val scenarioId = scenario.scenarioId
    val mobileIds = scenario.units.filter { unit ->
        val def = scenario.unitDefinitions[unit.typeId]
        def != null && def.building == null && def.movement.type != MovementType.NONE
    }.map { it.unitId }

    private val hook = spec.localAvoidancePolicy?.takeUnless { it === LocalAvoidancePolicy.DEFAULT }
    private val flow = spec.flowCostModulator?.takeUnless { it === FlowCostModulator.NONE }
    private val scene = InputCodec.scene(scenario)
    private val definitions = InputCodec.definitions(scenario.unitDefinitions)
    val sceneHash = sha256(scene.toString())
    val contentHash = sha256(definitions.toString())
    private val requested = JsonObject()
        .add("selection", InputCodec.value(spec.provenance.requestedSelection))
        .add("config", InputCodec.value(spec.config))
        .add("policy", spec.policyName).add("flow", spec.flowModulatorName)
    private val effective = JsonObject()
        .add("coreClasses", BuildIdentity.core).add("researchClasses", BuildIdentity.research)
        .add("gitSha", gitSha)
        .add("resolvedLayers", InputCodec.value(spec.provenance.resolvedLayers))
        .add("seed", seed).add("steps", spec.steps).add("priorWarmup", priorWarmup)
        .add("config", InputCodec.value(ctx.kinematicsConfig.copy(avoidanceThreads = ctx.effectiveAvoidanceThreads)))
        .add("policy", if (hook == null) "builtin" else "custom:" + spec.policyName)
        .add("flow", if (flow == null) "none" else "custom:" + spec.flowModulatorName)
        .add("parameters", InputCodec.value(spec.provenance.policyParameters))
        .add("gates", InputCodec.value(spec.gates))
        .add("safetyInterval", spec.safetySampleInterval).add("assertSafety", spec.assertSafetyInvariants)
        .add("scene", scene).add("definitionHashes", definitions)
        .add("workProfiles", InputCodec.workProfiles(scenario.unitDefinitions))
    private val missing = buildList {
        if (spec.provenance.requestedSelection == null) add("selection")
        if (spec.provenance.resolvedLayers == null) add("resolvedLayers")
        if (gitSha == "unknown") add("gitSha")
        if (hook != null || flow != null) {
            add("callback implementation and private state")
            if (spec.provenance.policyParameters == null) add("parameters")
        }
    }
    val receipt = JsonObject()
        .add("run", spec.experimentId).add("match", match).add("configLabel", spec.configLabel)
        .add("requested", requested).add("effective", effective)
        .add("sceneSha256", sceneHash).add("contentSha256", contentHash)
        .add("advanceDelta", "1 sim-tick").add("inMatchWarmupSteps", 0)
        .add("latency", "System.nanoTime around advance, all steps, includes observation materialization and " +
            "enabled freeze sampling, excludes orderIssuer, onStep, safety checks and trace writing")
        .add("observation", "host metrics after advance, final observation hash")
        .add("release", "one context per match, close in finally")
        .add("scope", "static grid masks and gids, immutable definition fields with resource basenames, no asset bytes")
        .add("missing", InputCodec.value(missing))
        .add("trace", trace).add("initialMobileIds", InputCodec.value(mobileIds))
}
