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

internal fun StateWriter.writeLedger(value: StepState) {
    stream.long(value.stepIndex)
    stream.double(value.simulationTime)
    stream.boolean(value.hasAdvanced)
    val firstStep = if (!value.hasAdvanced) {
        -1L
    } else {
        require(value.firstCommittedStep in 0L..value.stepIndex) {
            "Invalid ledger firstCommittedStep=${value.firstCommittedStep} for stepIndex=${value.stepIndex}"
        }
        value.firstCommittedStep
    }
    stream.long(firstStep)
    stream.long(value.revision)
    stream.int(value.combatFrame)
    stream.int(value.actionClock)
    stream.long(value.nextObjectId)
    stream.long(value.lastBirthSerial)
    optional(value.matchRuntime) { item -> writeMatchRuntimeState(item) }
    writeBuildingWork(value.buildingWork)
    optional(value.productionLedger) { item -> writeProductionLedger(item) }
    writeConstructionBlueprintPool(value.blueprintPool)
    writeDestroyedBuildingLog(value.destroyedBuildingLog)
    stream.long(value.lastScheduledBlueprintRevision)
    stream.long(value.forkEpoch)
    stream.long(value.separationInterventions)
    stream.long(value.lp2dCount)
    stream.long(value.lp3dFallbackCount)
}

internal fun StateReader.readLedger(value: StepState) {
    value.stepIndex = stream.long().also {
        require(it >= 0L) { "Negative ledger stepIndex: $it" }
    }
    value.simulationTime = stream.double().also {
        require(it.isFinite() && it >= 0.0) { "Invalid ledger simulationTime: $it" }
    }
    value.hasAdvanced = stream.boolean()
    value.firstCommittedStep = stream.long().also { first ->
        if (!value.hasAdvanced) {
            require(first == -1L) { "Unadvanced ledger must carry firstCommittedStep=-1, got $first" }
        } else {
            require(first in 0L..value.stepIndex) {
                "Invalid ledger firstCommittedStep=$first for authoritative stepIndex=${value.stepIndex}"
            }
        }
    }
    value.revision = stream.long()
    value.combatFrame = stream.int()
    value.actionClock = stream.int()
    value.nextObjectId = stream.long()
    value.lastBirthSerial = stream.long()
    value.matchRuntime = optional { readMatchRuntimeState() }
    value.buildingWork = readBuildingWork()
    value.productionLedger = optional { readProductionLedger() }
    value.blueprintPool = readConstructionBlueprintPool()
    value.destroyedBuildingLog = readDestroyedBuildingLog()
    value.lastScheduledBlueprintRevision = stream.long()
    value.forkEpoch = stream.long()
    value.separationInterventions = stream.long()
    value.lp2dCount = stream.long()
    value.lp3dFallbackCount = stream.long()
}

internal fun StateWriter.writeDiscoveries(value: StepState) {
    stream.map(value.buildingKnowledge) { key, item -> stream.string(key); writeBuildingKnowledge(item) }
    stream.map(value.pendingBuildingDiscoveries) { key, item -> stream.string(key); stream.map(item) { key1, item1 -> stream.int(key1.first); stream.int(key1.second); stream.long(item1) } }
    stream.map(value.pendingKnowledgeDiscoveries) { key, item -> stream.string(key); stream.map(item) { key1, item1 -> stream.int(key1.first); stream.int(key1.second); stream.long(item1) } }
}

internal fun StateReader.readDiscoveries(value: StepState) {
    value.buildingKnowledge = stream.map { stream.string() to readBuildingKnowledge() }
    value.pendingBuildingDiscoveries = stream.map { stream.string() to stream.map { Pair(stream.int(), stream.int()) to stream.long() } }
    value.pendingKnowledgeDiscoveries = stream.map { stream.string() to stream.map { Pair(stream.int(), stream.int()) to stream.long() } }
}

internal fun StateWriter.writeWindows(value: StepState) {
    stream.list(value.pendingEvents) { item -> writeEvent(item) }
    stream.list(value.pendingCohortMissionEvents) { item -> writeCohortMissionEvent(item) }
    stream.list(value.pendingProjectileEvents) { item -> writeProjectileEventObservation(item) }
    stream.list(value.pendingSoundTriggers) { item -> writeSoundTriggerObservation(item) }
    stream.list(value.deferredWindowEvents) { item -> writeEvent(item) }
    stream.list(value.deferredWindowCohortMissionEvents) { item -> writeCohortMissionEvent(item) }
    stream.list(value.deferredWindowProjectileEvents) { item -> writeProjectileEventObservation(item) }
    stream.list(value.deferredWindowSoundTriggers) { item -> stream.long(item.first); writeSoundTriggerObservation(item.second) }
}

internal fun StateReader.readWindows(value: StepState) {
    value.pendingEvents = stream.list { readEvent() }.toMutableList()
    value.pendingCohortMissionEvents = stream.list { readCohortMissionEvent() }.toMutableList()
    value.pendingProjectileEvents = stream.list { readProjectileEventObservation() }.toMutableList()
    value.pendingSoundTriggers = stream.list { readSoundTriggerObservation() }.toMutableList()
    value.deferredWindowEvents = stream.list { readEvent() }.toMutableList()
    value.deferredWindowCohortMissionEvents = stream.list { readCohortMissionEvent() }.toMutableList()
    value.deferredWindowProjectileEvents = stream.list { readProjectileEventObservation() }.toMutableList()
    value.deferredWindowSoundTriggers = stream.list { Pair(stream.long(), readSoundTriggerObservation()) }.toMutableList()
}
