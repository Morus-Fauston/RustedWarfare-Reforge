package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.sim.primitives.SelectorRandomSource
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveReceipt

/**
 * Authoritative script-shell entry points executing [com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitives]
 * directly without going through [OfflineSandboxHost] or emitting any `.rwrereplay` external action frames
 * (`ADR-031 §4` / `ENG-P040-001`).
 */
internal fun SimulationContext.validatePrimitiveSpawn(
    command: WorldPrimitiveCommand.Spawn,
    generation: Long,
    sequence: Long,
    targetSubWorldId: String? = null,
): SimulationError? = sandboxCommands.validatePrimitiveSpawn(command, generation, sequence, targetSubWorldId)

internal fun SimulationContext.advanceSandboxPrimitives(
    step: Step,
    commands: List<Triple<SandboxCommandRequest, SandboxCommand?, WorldPrimitiveCommand>>,
    materializeObservation: Boolean = true,
): Pair<Observation, List<SandboxCommandReceipt>> =
    sandboxCommands.advanceSandboxPrimitives(step, commands, materializeObservation)

internal fun SimulationContext.runtimeCameraCuesFor(
    playerId: String,
    afterSeq: Long,
): List<Pair<Long, OfflineCameraCue>> {
    val cues = currentStepState.pendingCameraCues
    if (cues.isEmpty()) return emptyList()
    val out = ArrayList<Pair<Long, OfflineCameraCue>>()
    for (entry in cues) {
        if (entry.first > afterSeq && entry.second.playerId == playerId) {
            out.add(entry)
        }
    }
    return out
}

fun SimulationContext.executePrimitiveFromScript(
    command: WorldPrimitiveCommand,
    defaultSubWorldId: String? = null,
    randomSource: SelectorRandomSource? = null,
): WorldPrimitiveReceipt {
    check(!isClosed) { "Simulation is closed" }
    if (!advancing) materializeRetainedSnapshotsBeforeInPlaceMutation()
    val receipt = worldPrimitives.execute(
        command = command,
        stepIndex = currentRecordingStepIndex,
        defaultSubWorldId = defaultSubWorldId,
        randomSource = randomSource,
    )
    if (!advancing && receipt.status == SandboxCommandStatus.APPLIED) invalidateObservation()
    return receipt
}

fun SimulationContext.executePrimitiveTextFromScript(
    text: String,
    defaultSubWorldId: String? = null,
    randomSource: SelectorRandomSource? = null,
): WorldPrimitiveReceipt {
    check(!isClosed) { "Simulation is closed" }
    return when (val parsed = WorldPrimitiveParser.parse(text, requireLeadingSlash = false)) {
        is WorldPrimitiveParseResult.Rejected -> WorldPrimitiveReceipt(
            status = SandboxCommandStatus.REJECTED,
            stepIndex = currentRecordingStepIndex,
            code = parsed.code,
            errorPosition = parsed.position,
            failedEntry = parsed.failedEntry,
        )
        is WorldPrimitiveParseResult.Parsed ->
            executePrimitiveFromScript(parsed.command, defaultSubWorldId, randomSource)
    }
}
