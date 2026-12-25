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

internal fun StateWriter.writeSandboxCommand(value: SandboxCommand) {
    when (value) {
        SandboxCommand.Help -> stream.int(0)
        is SandboxCommand.Credits -> { stream.int(1); writeCredits(value) }
        is SandboxCommand.Destroy -> { stream.int(2); writeDestroy(value) }
        is SandboxCommand.Health -> { stream.int(3); writeHealth(value) }
        is SandboxCommand.Spawn -> { stream.int(4); writeSpawn(value) }
        is SandboxCommand.SpawnBatch -> { stream.int(5); writeSpawnBatch(value) }
        is SandboxCommand.ProjectileBatch -> { stream.int(6); writeProjectileBatch(value) }
        is SandboxCommand.Teleport -> { stream.int(7); writeSandboxTeleport(value) }
        is SandboxCommand.Zone -> {
            stream.int(8)
            stream.boolean(value.unlock)
            stream.boolean(value.worldId != null)
            value.worldId?.let { stream.string(it) }
            stream.string(value.objectName)
        }
    }
}

internal fun StateReader.readSandboxCommand(): SandboxCommand = when (stream.int()) {
    0 -> SandboxCommand.Help
    1 -> readCredits()
    2 -> readDestroy()
    3 -> readHealth()
    4 -> readSpawn()
    5 -> readSpawnBatch()
    6 -> readProjectileBatch()
    7 -> readSandboxTeleport()
    8 -> SandboxCommand.Zone(
        unlock = stream.boolean(),
        worldId = if (stream.boolean()) stream.string() else null,
        objectName = stream.string(),
    )
    else -> error("Unknown sandbox command")
}

internal fun StateWriter.writeHost(host: OfflineSandboxHost) {
    require(host.context.world === world)
    stream.boolean(host.deploymentEnabled)
    stream.long(host.generation)
    stream.list(host.requests.values) { record ->
        when (val identity = record.identity) {
            is String -> { boolean(true); string(identity) }
            is SandboxCommandRequest -> { boolean(false); writeSandboxCommandRequest(identity) }
            else -> error("Invalid sandbox request")
        }
        writeSandboxCommandReceipt(record.receipt)
    }
}

internal fun StateReader.readHost(context: SimulationContext): OfflineSandboxHost {
    val host = OfflineSandboxHost(checkNotNull(context.rootScenario), stream.boolean(), stream.long(), emptyList(), null, context)
    val count = stream.int()
    require(count in 0..1024 && (count == 0 || host.deploymentEnabled))
    repeat(count) {
        val identity = if (stream.boolean()) stream.string() else readSandboxCommandRequest()
        val receipt = readSandboxCommandReceipt().copy(worldId = world.id)
        val seq = receipt.sequence
        require(seq > 0 && receipt.generation == host.generation)
        if (identity is SandboxCommandRequest) require(identity.sequence == seq && identity.generation == host.generation)
        require(host.requests.put(seq, OfflineSandboxHost.SeenRequest(identity, receipt)) == null)
        if (receipt.status == SandboxCommandStatus.QUEUED) {
            require(identity is SandboxCommandRequest)
            val legacyCmd = receipt.command
            if (legacyCmd != null) {
                host.pending[seq] = identity to legacyCmd
            } else {
                val parsed = com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser.parse(
                    identity.text,
                    requireLeadingSlash = true,
                )
                require(parsed is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Parsed) {
                    "Queued primitive request cannot be restored: ${identity.text}"
                }
                val restoredReceipt = receipt.copy(primitiveCommand = parsed.command)
                host.requests[seq] = OfflineSandboxHost.SeenRequest(identity, restoredReceipt)
                host.pendingPrimitives[seq] = identity to parsed.command
            }
        }
    }
    return host
}
