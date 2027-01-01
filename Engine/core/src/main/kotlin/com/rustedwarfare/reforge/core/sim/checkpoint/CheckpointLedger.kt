package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.script.ScriptValue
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

internal fun StateWriter.writeCustomState(state: StepState, input: Scenario) {
    stream.map(state.customBalances.toSortedMap()) { player, values ->
        string(player)
        map(values.toSortedMap()) { key, amount -> string(key); double(amount) }
    }
    SubWorldStateMount.syncMounted(state)
    for (world in input.effectiveSubWorlds()) {
        if (state.subWorlds?.getValue(world.worldId)?.destroyed == true) continue
        val current = state.subWorlds?.getValue(world.worldId)?.state ?: state
        stream.string(world.worldId)
        stream.map(current.slots.attached()) { id, overlay ->
            string(id)
            string(overlay.originalType)
            double(overlay.timerStart)
            map(overlay.reserved) { name, amount -> string(name); double(amount) }
            list(overlay.tags) { string(it) }
            list(overlay.scriptTags.sorted()) { string(it) }
            map(overlay.resources) { key, amount -> string(key); double(amount) }
            fun writePatch(patch: StatPatch) {
                optional(patch.maxHp) { double(it) }
                optional(patch.maxShield) { double(it) }
                optional(patch.armour) { double(it) }
                double(patch.damage)
                double(patch.fireRate)
                double(patch.range)
                double(patch.speed)
                double(patch.taken)
                optional(patch.sight) { int(it) }
                optional(patch.displayName) { string(it) }
                long(patch.untilStep)
                optional(patch.attackRange) { double(it) }
                map(patch.extra) { key, value -> string(key); double(value) }
            }
            map(overlay.patches) { key, patch -> string(key); writePatch(patch) }
            optional(overlay.suspended) { writePatch(it) }
            fun handle(ref: UnitReference?) {
                optional(ref?.resolve(current.slots)) { unit ->
                    string(unit.unitId)
                    optional(unit.objectId) { long(it) }
                }
            }
            handle(overlay.customTarget1)
            handle(overlay.customTarget2)
            handle(overlay.attacker)
            optional(overlay.convertedAt) { double(it) }
            boolean(overlay.invulnerable)
            optional(overlay.damagedAt) { double(it) }
            optional(overlay.traits) {
                double(it.hp)
                double(it.shield)
                int(it.delay)
                boolean(it.invulnerable)
                boolean(it.stunImmune)
                boolean(it.untargetable)
                boolean(it.holdFire)
            }
            optional(overlay.hitStep) { long(it) }
            fun writeCell(key: String, cell: UnitMemory) {
                string(key)
                int(cell.type.ordinal)
                when (cell) {
                    is UnitMemory.Flag -> boolean(cell.value)
                    is UnitMemory.Number -> double(cell.value)
                    is UnitMemory.Text -> string(cell.value)
                    is UnitMemory.Target -> { boolean(false); handle(cell.value) }
                    is UnitMemory.Marker -> {
                        boolean(true)
                        writePosition(cell.value.position)
                        double(cell.value.height)
                        double(cell.value.heading)
                        string(cell.value.owner)
                    }
                }
            }
            map(overlay.memory) { name, cell -> writeCell(name, cell) }
            map(overlay.variables.orEmpty()) { name, cell -> string(name); writeScriptValue(cell) }
        }
    }
}

private fun CheckpointReader.readBalances(registry: Map<String, CustomResourceDefinition>): MutableMap<String, Double> =
    map {
        val key = string()
        val resource = registry.getValue(key)
        key to double().also { require(it.isFinite() && it in resource.minimum..resource.maximum) }
    }.toSortedMap()

internal fun StateReader.readCustomState(state: StepState, input: Scenario) {
    state.scriptSidecar = com.rustedwarfare.reforge.core.sim.primitives.UnitScriptSidecar.EMPTY
    val families = conversionSchemas(input.unitDefinitions.values)
    state.customBalances.clear()
    state.balanceRevision++
    state.customBalances.putAll(stream.map {
        val player = string()
        require(input.players.any { it.playerId == player } ||
            com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(player))
        player to readBalances(state.customResources)
    })
    SubWorldStateMount.syncMounted(state)
    for (world in input.effectiveSubWorlds()) {
        if (state.subWorlds?.getValue(world.worldId)?.destroyed == true) continue
        val current = state.subWorlds?.getValue(world.worldId)?.state ?: state
        require(stream.string() == world.worldId)
        val records = stream.map {
            val unit = current.units.getValue(string())
            require(current.slots[unit.slotIndex] === unit)
            unit.unitId to readOverlay(current, unit, input, families)
        }
        for (unit in current.units.values) if (unit.slotIndex >= 0) {
            val data = records[unit.unitId]
            current.slots.install(unit, data)
            if (data != null && data.scriptTags.isNotEmpty()) state.ensureMutableScriptSidecar().indexTags(unit.unitId, data.scriptTags)
        }
    }
}

private fun StateReader.readOverlay(state: StepState, unit: MutableUnit, input: Scenario,
    families: Map<String, CustomUnitSchema>,
): UnitInstanceOverlay {
    val overlay = UnitInstanceOverlay(stream.string())
    val schema = families[overlay.originalType] ?: input.unitDefinitions.getValue(overlay.originalType).customSchema
    overlay.timerStart = stream.double().also { require(it.isFinite() && it >= 0.0) }
    overlay.reserved = stream.map {
        val name = string()
        require(name == "credits" || name in state.customResources || name in unit.definition.customSchema.local)
        name to double().also { require(it.isFinite()) }
    }
    for (tag in stream.list { string() }) require(tag.isNotBlank() && overlay.tags.add(tag))
    val tags = stream.list { string().also { require(it.isNotBlank()) } }
    if (tags.isNotEmpty()) overlay.scriptTags = java.util.Collections.unmodifiableSet(tags.toSet())
    overlay.resources.putAll(stream.readBalances(schema.local + unit.definition.customSchema.local))
    fun CheckpointReader.readPatch() = StatPatch(optional { double() }, optional { double() }, optional { double() },
            double(), double(), double(), double(), taken = double(), sight = optional { int() },
            displayName = optional { string() }, untilStep = long(), attackRange = optional { double() },
            extra = map { string() to double() })
    val patches = stream.map { string() to readPatch() }
    overlay.suspended = optional { stream.readPatch() }
    for ((id, patch) in patches) overlay.patch(id, patch)
    fun handle() = optional {
        val target = state.units.getValue(stream.string())
        require(target.objectId == optional { stream.long() })
        state.slots.reference(target)
    }
    overlay.customTarget1 = handle()
    overlay.customTarget2 = handle()
    overlay.attacker = handle()
    overlay.convertedAt = optional { stream.double().also { require(it.isFinite() && it >= 0.0) } }
    overlay.invulnerable = stream.boolean()
    overlay.damagedAt = optional { stream.double().also { require(it.isFinite() && it >= 0.0) } }
    overlay.traits = optional { with(stream) {
        UnitTraits(double(), double(), int(), boolean(), boolean(), boolean(), boolean())
    } }
    overlay.hitStep = optional { stream.long() }
    fun CheckpointReader.readCell(): Pair<String, UnitMemory> {
        val key = string()
        val type = LogicType.entries.getOrNull(int()) ?: error("Invalid memory type")
        require((unit.definition.customSchema.cellType(key) ?: schema.cellType(key)) == type)
        return key to when (type) {
            LogicType.BOOLEAN -> UnitMemory.Flag(boolean())
            LogicType.NUMBER -> UnitMemory.Number(double())
            LogicType.STRING -> UnitMemory.Text(string())
            LogicType.UNIT -> if (boolean()) UnitMemory.Marker(UnitMarker(readPosition(),double(),double(),string()))
                else UnitMemory.Target(handle())
        }
    }
    overlay.memory.putAll(stream.map { readCell() })
    overlay.variables = stream.map {
        val name = string()
        val value = readScriptValue(null)
        require(name.isNotBlank() && (value is ScriptValue.IntVal || value is ScriptValue.FloatVal ||
            value is ScriptValue.BoolVal || value is ScriptValue.StrVal))
        name to value
    }.takeIf { it.isNotEmpty() }?.toSortedMap()
    return overlay
}
