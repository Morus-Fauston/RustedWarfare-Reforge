package com.rustedwarfare.reforge.client.session
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.SandboxCommandRequest
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.SandboxCommands
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.util.Locale
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.diagnostics.*

/**
 * Deep module encapsulating free-sandbox cheat / deployment / projectile-injection bridge state,
 * request sequencing, deferred receipt settlement, and evidence logging (`ENG-P024-006`).
 */
internal class SandboxCheatsBridge(
    private val commandHost: OfflineSandboxHost,
    private val commandWorld: WorldHandle,
    private val generation: Long,
    private val evidence: ClientEvidence,
    private val activeWorldIdProvider: () -> String? = { null },
    private val nextStepProvider: () -> Long,
) {
    private var commandSequence = commandHost.highestRequestSequence
    private val pendingSandboxRequests = commandHost.queuedRequests.associateByTo(linkedMapOf()) { it.sequence }
    private val bridgeSequences = linkedMapOf<String, Long>()
    private val deployedProjectileIds = linkedSetOf<Long>()

    var lastSandboxReceipt: SandboxCommandReceipt? = null
        private set

    var sandboxCommandFeedback: String = SandboxCommands.HELP
        private set

    val hasDeployedProjectileEvidence: Boolean
        get() = deployedProjectileIds.isNotEmpty() && evidence !== ClientEvidence.NONE

    fun submitCommand(text: String): SandboxCommandReceipt = submitRequest { sequence ->
        SandboxCommandRequest(sequence, commandWorld, generation, text, defaultSubWorldId = activeWorldIdProvider())
    }

    fun submitBatch(batch: SandboxCommand.SpawnBatch): SandboxCommandReceipt = submitRequest { sequence ->
        SandboxCommandRequest(sequence, commandWorld, generation, "", batch = batch, defaultSubWorldId = activeWorldIdProvider())
    }

    fun submitProjectiles(batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt = submitRequest { sequence ->
        SandboxCommandRequest(sequence, commandWorld, generation, "", projectiles = batch, defaultSubWorldId = activeWorldIdProvider())
    }

    fun submitProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt {
        val sequence = bridgeSequences[requestId]
        if (sequence != null) {
            return commandHost.submit(
                SandboxCommandRequest(sequence, commandWorld, generation, "", projectiles = batch, defaultSubWorldId = activeWorldIdProvider()),
            )
        }
        val receipt = submitProjectiles(batch)
        if (receipt.status == SandboxCommandStatus.QUEUED || commandHost.receipt(receipt.sequence) != null) {
            bridgeSequences[requestId] = receipt.sequence
        }
        return receipt
    }

    fun receipt(sequence: Long): SandboxCommandReceipt? = commandHost.receipt(sequence)

    fun onTickAdvanced(canDeploy: Boolean) {
        if (pendingSandboxRequests.isNotEmpty()) {
            for ((sequence, request) in pendingSandboxRequests.toMap()) {
                val result = checkNotNull(commandHost.receipt(sequence))
                if (result.status != SandboxCommandStatus.QUEUED) {
                    recordReceipt(request, result)
                    pendingSandboxRequests.remove(sequence)
                }
            }
        }
        if (canDeploy && deployedProjectileIds.isNotEmpty()) {
            evidence.record("sandbox-projectile-sample") {
                val samples = commandHost.projectileEvidence(deployedProjectileIds)
                deployedProjectileIds.retainAll(samples.filter { it.kind == "live" }.map { it.objectId }.toSet())
                mapOf(
                    "generation" to generation,
                    "stepIndex" to (nextStepProvider() - 1),
                    "projectiles" to samples.map {
                        mapOf(
                            "objectId" to it.objectId,
                            "kind" to it.kind,
                            "x" to it.position.x,
                            "y" to it.position.y,
                            "interceptorUnitId" to it.interceptorUnitId,
                        )
                    },
                )
            }
        }
    }

    fun clear() {
        pendingSandboxRequests.clear()
        deployedProjectileIds.clear()
    }

    private fun submitRequest(requestFor: (Long) -> SandboxCommandRequest): SandboxCommandReceipt {
        commandSequence = Math.incrementExact(commandSequence)
        val request = requestFor(commandSequence)
        val result = commandHost.submit(request)
        if (result.status == SandboxCommandStatus.QUEUED) {
            pendingSandboxRequests[result.sequence] = request
        }
        recordReceipt(request, result)
        return result
    }

    private fun recordReceipt(request: SandboxCommandRequest, result: SandboxCommandReceipt) {
        lastSandboxReceipt = result
        deployedProjectileIds.addAll(result.projectileIds.values)
        val funding = result.credits
        val unitChange = result.unitChange
        sandboxCommandFeedback = when (result.status) {
            SandboxCommandStatus.HELP -> SandboxCommands.HELP
            SandboxCommandStatus.QUEUED -> "Queued for next simulation step"
            SandboxCommandStatus.APPLIED -> when {
                funding != null -> "Credits for ${funding.playerId} ${funding.before} to ${funding.after}"
                unitChange?.destroyed == true -> "Destroyed ${unitChange.unitId}"
                unitChange != null -> "Health for ${unitChange.unitId} ${unitChange.healthBefore} to ${unitChange.healthAfter}"
                result.command is SandboxCommand.Teleport ->
                    "Teleported ${result.generated.size.takeIf { it > 0 } ?: if (result.unitId != null) 1 else 0} unit(s)"
                result.command == null && result.primitiveCommand != null -> when (val prim = result.primitiveCommand) {
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Modify ->
                        if (prim.kind == "uvar") result.generated.entries.joinToString { (id,value) ->
                            "$id ${prim.options.getValue("name")}=$value"
                        } else "${prim.kind} (${result.affectedUnitIds.size} affected)"
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Remove ->
                        "Removed ${result.affectedUnitIds.size} unit(s)" +
                            if (result.protectedSkippedCount > 0) " (${result.protectedSkippedCount} protected)" else ""
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Owner ->
                        "Changed owner of ${result.affectedUnitIds.size} unit(s) to ${prim.ownerPlayerId}"
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Tag ->
                        "${if (prim.add) "Added" else "Removed"} tag '${prim.tagName}' on ${result.affectedUnitIds.size} unit(s)"
                    is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.ProtectRemove ->
                        if (prim.add) "Added protect_remove rule" else "Cleared protect_remove rule"
                    else -> "Applied (${result.affectedUnitIds.size} affected)"
                }
                result.unitId != null -> "Spawned ${result.unitId}"
                result.projectileIds.isNotEmpty() -> "Deployed ${result.projectileIds.size} projectiles"
                else -> "Spawned ${result.generated.size} units"
            }
            SandboxCommandStatus.REJECTED -> "Rejected: ${result.code}" +
                (result.errorPosition?.let { " at character $it" } ?: "") +
                (result.failedEntry?.let { " in entry ${it + 1}" } ?: "")
        }
        evidence.record("sandbox-command") {
            val command = result.command as? SandboxCommand.Spawn
            val credits = result.command as? SandboxCommand.Credits
            val unitControl = when (val operation = result.command) {
                is SandboxCommand.Destroy -> mapOf("operation" to "destroy", "unitId" to operation.unitId)
                is SandboxCommand.Health -> mapOf("operation" to "health", "unitId" to operation.unitId, "amount" to operation.amount)
                else -> null
            }
            mapOf(
                "requestSequence" to result.sequence,
                "generation" to result.generation,
                "worldId" to result.worldId,
                "stepIndex" to (result.stepIndex ?: nextStepProvider()),
                "status" to result.status.name,
                "input" to request.text.take(512),
                "parameters" to command?.let {
                    mapOf(
                        "type" to it.typeId,
                        "x" to it.position.x,
                        "y" to it.position.y,
                        "owner" to it.ownerPlayerId,
                        "heading" to it.heading,
                        "state" to it.state.name.lowercase(Locale.ROOT),
                    )
                },
                "unitId" to result.unitId,
                "generated" to result.generated,
                "failedEntry" to result.failedEntry,
                "projectileIds" to result.projectileIds.takeIf { it.isNotEmpty() },
                "credits" to credits?.let {
                    mapOf(
                        "player" to it.playerId,
                        "amount" to it.amount.toString(),
                        "before" to result.credits?.before,
                        "after" to result.credits?.after,
                    )
                },
                "unitControl" to unitControl?.plus(
                    mapOf(
                        "healthBefore" to unitChange?.healthBefore,
                        "healthAfter" to unitChange?.healthAfter,
                        "destroyed" to unitChange?.destroyed,
                    ),
                ),
                "code" to result.code,
                "errorPosition" to result.errorPosition,
            )
        }
    }
}
