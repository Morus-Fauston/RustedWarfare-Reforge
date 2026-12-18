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
    val scenario: Scenario get() = checkNotNull(context.currentScenario)
    val nextStep: Long get() = context.stepIndex + 1
}

/** Capture at an idle, committed boundary on the local simulation host. */
fun CheckpointWriter.writeWorld(context: SimulationContext, attachment: ClientViewAttachment? = null,
    host: OfflineSandboxHost? = null,
) {
    context.atCheckpointBoundary {
        require(context.localAvoidancePolicy == null && context.flowCostModulator == null) {
            "Custom navigation policies do not support checkpointing"
        }
        val input = checkNotNull(context.currentScenario)
        val state = context.currentStepState
        with(StateWriter(this, input.unitDefinitions)) {
            stream.int(context.movePlanningBudgetPerStep)
            writeKinematicsExperimentConfig(context.kinematicsConfig)
            stream.boolean(context.trafficSeparationEnabled)
            writeScenario(input)
            writeOrders(context)
            writeSeats(context.aiSession)
            writeLedger(state)
            writeEntities(state)
            writeCohortMissionRegistry(state.cohortMissions)
            writeSight(context)
            writeIndex(state)
            writeAudio(context.soundAuthority)
            writeNavigation(state)
            writeExclusions()
            writeSurvey(state.driverPassages)
            writePublication(state)
            optional(host) { writeHost(it) }
            optional(attachment) { stream.list(it.bytes.asList()) { byte -> int(byte.toInt()) } }
        }
    }
}

/** Resolve immutable definitions against the verified pack, then bind all capabilities to a new world. */
fun CheckpointReader.readWorld(
    map: MapDefinition,
    definitions: Map<String, UnitDefinition>,
    kinematics: KinematicsExperimentConfig? = null,
    plugins: (String) -> CheckpointAiController? = { null },
): RestoredMatch = with(StateReader(this, map, definitions)) {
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
        readEntities(state)
        state.cohortMissions = readCohortMissionRegistry()
        readSight(context)
        readIndex(state)
        readAudio(context.soundAuthority)
        readNavigation(state)
        readExclusions()
        readSurvey(state.driverPassages)
        readPublication(context)
        state.validate(input)
        val host = optional { readHost(context) }
        val view = optional { ClientViewAttachment(stream.list { int().toByte() }.toByteArray()) }
        RestoredMatch(context, view, host)
    } catch (failure: Throwable) {
        context.close()
        throw failure
    }
}
