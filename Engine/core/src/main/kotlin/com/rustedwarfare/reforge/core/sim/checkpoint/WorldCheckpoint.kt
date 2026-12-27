package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/** Opaque local view data. Simulation never inspects the contents. */
class ClientViewAttachment(val bytes: ByteArray)
class RestoredMatch internal constructor(
    val context: SimulationContext,
    val attachment: ClientViewAttachment?,
    val host: OfflineSandboxHost?,
) {
    val scenario: Scenario get() = checkNotNull(context.rootScenario)
    val nextStep: Long get() = context.stepIndex + 1
}

/** Capture at an idle, committed boundary on the local simulation host (`RWRESAVE FORMAT = 4`). */
fun CheckpointWriter.writeWorld(context: SimulationContext, attachment: ClientViewAttachment? = null,
    host: OfflineSandboxHost? = null,
) {
    context.atCheckpointBoundary {
        require(context.localAvoidancePolicy == null && context.flowCostModulator == null) {
            "Custom navigation policies do not support checkpointing"
        }
        val input = checkNotNull(context.rootScenario)
        val state = context.currentStepState
        with(StateWriter(this, input.unitDefinitions)) {
            stream.int(context.movePlanningBudgetPerStep)
            writeKinematicsExperimentConfig(context.kinematicsConfig)
            stream.boolean(context.trafficSeparationEnabled)
            writeScenario(input)
            writeOrders(context)
            writeSeats(context.aiSession)
            writeLedger(state)
            writeMultiWorldTransfersAndLocks(state)
            writeAllSubWorlds(context, input)
            writeCustomState(state, input)
            writeDynamicWorldAndScriptState(context, state)
            writeAudio(context.soundAuthority)
            writePublication(state)
            optional(host) { writeHost(it) }
            optional(attachment) { stream.values(it.bytes) }
        }
    }
}

/**
 * Resolve immutable definitions against the verified pack, then bind all capabilities to a new world.
 * Preserves the single-[MapDefinition] signature so `:Engine:research` and `:Engine:scenario-test`
 * compile unchanged (`ENG-P039-006`).
 */
fun CheckpointReader.readWorld(
    map: MapDefinition,
    definitions: Map<String, UnitDefinition>,
    kinematics: KinematicsExperimentConfig? = null,
    plugins: (String) -> CheckpointAiController? = { null },
): RestoredMatch = readWorldInternal(
    primaryMap = map,
    subWorldMaps = emptyMap(),
    definitions = definitions,
    kinematics = kinematics,
    plugins = plugins,
)

/** Multi-world overload restoring a `.map` [LoadedMapPackage] (`RWRESAVE FORMAT = 4`). */
fun CheckpointReader.readWorld(
    mapPackage: LoadedMapPackage,
    definitions: Map<String, UnitDefinition>,
    kinematics: KinematicsExperimentConfig? = null,
    plugins: (String) -> CheckpointAiController? = { null },
): RestoredMatch = readWorldInternal(
    primaryMap = mapPackage.defaultSubWorld.map,
    subWorldMaps = mapPackage.worlds.associate { it.id to it.map },
    definitions = definitions,
    kinematics = kinematics,
    plugins = plugins,
    compiledScript = mapPackage.compiledScript,
    scriptEntry = mapPackage.entryScript,
    scriptSources = mapPackage.scripts,
)

/** Multi-world overload restoring explicit `worldId -> MapDefinition` bindings (`RWRESAVE FORMAT = 4`). */
fun CheckpointReader.readWorld(
    subWorldMaps: Map<String, MapDefinition>,
    defaultWorldId: String,
    definitions: Map<String, UnitDefinition>,
    kinematics: KinematicsExperimentConfig? = null,
    plugins: (String) -> CheckpointAiController? = { null },
): RestoredMatch = readWorldInternal(
    primaryMap = subWorldMaps.getValue(defaultWorldId),
    subWorldMaps = subWorldMaps,
    definitions = definitions,
    kinematics = kinematics,
    plugins = plugins,
)

internal fun CheckpointReader.readWorldInternal(
    primaryMap: MapDefinition,
    subWorldMaps: Map<String, MapDefinition>,
    definitions: Map<String, UnitDefinition>,
    kinematics: KinematicsExperimentConfig?,
    plugins: (String) -> CheckpointAiController?,
    compiledScript: com.rustedwarfare.reforge.core.sim.script.CompiledMapScript? = null,
    scriptEntry: String? = null,
    scriptSources: Map<String, String> = emptyMap(),
): RestoredMatch = with(StateReader(this, primaryMap, definitions, subWorldMaps, compiledScript, scriptEntry, scriptSources)) {
    val budget = stream.int().also { require(it > 0) }
    val saved = readKinematicsExperimentConfig()
    val physics = saved.copy(avoidanceThreads = kinematics?.avoidanceThreads ?: saved.avoidanceThreads)
    val separation = stream.boolean()
    val input = readScenario()
    val initialized = SimulationContext(movePlanningBudgetPerStep = budget, initialKinematicsConfig = physics).initialize(input)
    require(initialized is InitResult.Accepted)
    val context = initialized.context
    try {
        val state = context.currentStepState
        context.trafficSeparationEnabled = separation
        readOrders(context)
        // Registration analyzes the initial terrain and populates navigation caches.
        // Run it against launch knowledge before replacing those caches with the saved ones.
        readSeats(context.aiSession, plugins)
        readLedger(state)
        require(state.hasAdvanced)
        val savedActiveWorldId = readMultiWorldTransfersAndLocks(state)
        readAllSubWorlds(context, input, savedActiveWorldId)
        readCustomState(state, input)
        readDynamicWorldAndScriptState(context, state, input)
        readAudio(context.soundAuthority)
        readPublication(context)
        val host = optional { readHost(context) }
        val view = optional { ClientViewAttachment(stream.readByteArray()) }
        RestoredMatch(context, view, host)
    } catch (failure: Throwable) {
        context.close()
        throw failure
    }
}
