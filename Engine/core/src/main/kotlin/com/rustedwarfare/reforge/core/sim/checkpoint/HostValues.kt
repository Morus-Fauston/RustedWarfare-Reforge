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

internal fun StateWriter.writeSandboxCommandRequest(value: SandboxCommandRequest) {
    stream.long(value.sequence)
    require(value.world === world)
    stream.long(value.generation)
    stream.string(value.text)
    optional(value.batch) { item -> writeSpawnBatch(item) }
    optional(value.projectiles) { item -> writeProjectileBatch(item) }
    optional(value.defaultSubWorldId) { item -> stream.string(item) }
}

internal fun StateReader.readSandboxCommandRequest(): SandboxCommandRequest = SandboxCommandRequest(
    sequence = stream.long(),
    world = world,
    generation = stream.long(),
    text = stream.string(),
    batch = optional { readSpawnBatch() },
    projectiles = optional { readProjectileBatch() },
    defaultSubWorldId = optional { stream.string() },
)

internal fun StateWriter.writeSandboxCommandReceipt(value: SandboxCommandReceipt) {
    stream.long(value.sequence)
    stream.long(value.generation)
    stream.string(value.worldId)
    stream.int(value.status.ordinal)
    optional(value.command) { item -> writeSandboxCommand(item) }
    optional(value.stepIndex) { item -> stream.long(item) }
    optional(value.unitId) { item -> stream.string(item) }
    optional(value.code) { item -> stream.string(item) }
    optional(value.errorPosition) { item -> stream.int(item) }
    stream.map(value.generated) { key, item -> stream.string(key); stream.string(item) }
    optional(value.failedEntry) { item -> stream.int(item) }
    stream.map(value.projectileIds) { key, item -> stream.string(key); stream.long(item) }
    optional(value.credits) { item -> writeSandboxCreditChange(item) }
    optional(value.unitChange) { item -> writeSandboxUnitChange(item) }
}

internal fun StateReader.readSandboxCommandReceipt(): SandboxCommandReceipt = SandboxCommandReceipt(
    sequence = stream.long(),
    generation = stream.long(),
    worldId = stream.string(),
    status = stream.ordinal(SandboxCommandStatus.entries),
    command = optional { readSandboxCommand() },
    stepIndex = optional { stream.long() },
    unitId = optional { stream.string() },
    code = optional { stream.string() },
    errorPosition = optional { stream.int() },
    generated = java.util.Collections.unmodifiableMap(stream.map { stream.string() to stream.string() }),
    failedEntry = optional { stream.int() },
    projectileIds = java.util.Collections.unmodifiableMap(stream.map { stream.string() to stream.long() }),
    credits = optional { readSandboxCreditChange() },
    unitChange = optional { readSandboxUnitChange() },
)

internal fun StateWriter.writeCredits(value: SandboxCommand.Credits) {
    stream.string(value.playerId)
    stream.long(value.amount)
}

internal fun StateReader.readCredits(): SandboxCommand.Credits = SandboxCommand.Credits(
    playerId = stream.string(),
    amount = stream.long(),
)

internal fun StateWriter.writeDestroy(value: SandboxCommand.Destroy) {
    stream.string(value.unitId)
}

internal fun StateReader.readDestroy(): SandboxCommand.Destroy = SandboxCommand.Destroy(
    unitId = stream.string(),
)

internal fun StateWriter.writeHealth(value: SandboxCommand.Health) {
    stream.string(value.unitId)
    stream.double(value.amount)
}

internal fun StateReader.readHealth(): SandboxCommand.Health = SandboxCommand.Health(
    unitId = stream.string(),
    amount = stream.double(),
)

internal fun StateWriter.writeSpawnBatch(value: SandboxCommand.SpawnBatch) {
    stream.list(value.entries) { item -> writeDeployment(item) }
}

internal fun StateReader.readSpawnBatch(): SandboxCommand.SpawnBatch = SandboxCommand.SpawnBatch(
    entries = immutable(stream.list { readDeployment() }),
)

internal fun StateWriter.writeProjectileBatch(value: SandboxCommand.ProjectileBatch) {
    stream.list(value.entries) { item -> writeProjectileDeployment(item) }
}

internal fun StateReader.readProjectileBatch(): SandboxCommand.ProjectileBatch = SandboxCommand.ProjectileBatch(
    entries = immutable(stream.list { readProjectileDeployment() }),
)

internal fun StateWriter.writeSandboxCreditChange(value: SandboxCreditChange) {
    stream.string(value.playerId)
    stream.string(value.before)
    stream.string(value.after)
}

internal fun StateReader.readSandboxCreditChange(): SandboxCreditChange = SandboxCreditChange(
    playerId = stream.string(),
    before = stream.string(),
    after = stream.string(),
)

internal fun StateWriter.writeSandboxUnitChange(value: SandboxUnitChange) {
    stream.string(value.unitId)
    optional(value.healthBefore) { item -> stream.double(item) }
    optional(value.healthAfter) { item -> stream.double(item) }
    stream.boolean(value.destroyed)
}

internal fun StateReader.readSandboxUnitChange(): SandboxUnitChange = SandboxUnitChange(
    unitId = stream.string(),
    healthBefore = optional { stream.double() },
    healthAfter = optional { stream.double() },
    destroyed = stream.boolean(),
)

internal fun StateWriter.writeDeployment(value: SandboxCommand.Deployment) {
    stream.string(value.alias)
    writeSpawn(value.spawn)
}

internal fun StateReader.readDeployment(): SandboxCommand.Deployment = SandboxCommand.Deployment(
    alias = stream.string(),
    spawn = readSpawn(),
)

internal fun StateWriter.writeProjectileDeployment(value: SandboxCommand.ProjectileDeployment) {
    stream.string(value.alias)
    stream.string(value.sourceUnitId)
    stream.string(value.targetUnitId)
    optional(value.weapon) { item -> stream.string(item) }
}

internal fun StateReader.readProjectileDeployment(): SandboxCommand.ProjectileDeployment = SandboxCommand.ProjectileDeployment(
    alias = stream.string(),
    sourceUnitId = stream.string(),
    targetUnitId = stream.string(),
    weapon = optional { stream.string() },
)

internal fun StateWriter.writeSpawn(value: SandboxCommand.Spawn) {
    stream.string(value.typeId)
    writePosition(value.position)
    stream.string(value.ownerPlayerId)
    stream.double(value.heading)
    stream.int(value.state.ordinal)
}

internal fun StateReader.readSpawn(): SandboxCommand.Spawn = SandboxCommand.Spawn(
    typeId = stream.string(),
    position = readPosition(),
    ownerPlayerId = stream.string(),
    heading = stream.double(),
    state = stream.ordinal(SandboxInitialState.entries),
)

internal fun StateWriter.writeSandboxTeleport(value: SandboxCommand.Teleport) {
    when (val src = value.source) {
        is SandboxCommand.TeleportSource.UnitId -> {
            stream.int(0)
            stream.string(src.unitId)
        }
        is SandboxCommand.TeleportSource.RegionObject -> {
            stream.int(1)
            optional(src.worldId) { stream.string(it) }
            stream.string(src.objectName)
        }
    }
    when (val dst = value.destination) {
        is SandboxCommand.TeleportDestination.Coordinates -> {
            stream.int(0)
            optional(dst.worldId) { stream.string(it) }
            writePosition(dst.position)
        }
        is SandboxCommand.TeleportDestination.RegionObject -> {
            stream.int(1)
            optional(dst.worldId) { stream.string(it) }
            stream.string(dst.objectName)
        }
    }
    stream.double(value.deadzoneTiles)
}

internal fun StateReader.readSandboxTeleport(): SandboxCommand.Teleport {
    val src = when (stream.int()) {
        0 -> SandboxCommand.TeleportSource.UnitId(stream.string())
        1 -> SandboxCommand.TeleportSource.RegionObject(optional { stream.string() }, stream.string())
        else -> error("Unknown teleport source")
    }
    val dst = when (stream.int()) {
        0 -> SandboxCommand.TeleportDestination.Coordinates(optional { stream.string() }, readPosition())
        1 -> SandboxCommand.TeleportDestination.RegionObject(optional { stream.string() }, stream.string())
        else -> error("Unknown teleport destination")
    }
    return SandboxCommand.Teleport(src, dst, stream.double())
}
