package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.navigation.*

import java.util.Collections
import java.security.MessageDigest
import com.rustedwarfare.reforge.core.sim.runtime.*

data class SandboxCommandRequest(
    val sequence: Long,
    val world: WorldHandle,
    val generation: Long,
    val text: String,
    val batch: SandboxCommand.SpawnBatch? = null,
    val projectiles: SandboxCommand.ProjectileBatch? = null,
    val defaultSubWorldId: String? = null,
) {
    constructor(sequence: Long, world: WorldHandle, generation: Long, batch: SandboxCommand.SpawnBatch) :
        this(sequence, world, generation, "", batch)
    constructor(sequence: Long, world: WorldHandle, generation: Long, projectiles: SandboxCommand.ProjectileBatch) :
        this(sequence, world, generation, "", projectiles = projectiles)
}
enum class SandboxCommandStatus { QUEUED, HELP, APPLIED, REJECTED }
/** Exact ledger values as text, preserving integer and fractional balances in the same receipt. */
data class SandboxCreditChange(val playerId: String, val before: String, val after: String)
data class SandboxUnitChange(val unitId: String, val healthBefore: Double?, val healthAfter: Double?, val destroyed: Boolean)

data class SandboxCommandReceipt(val sequence: Long, val generation: Long, val worldId: String,
    val status: SandboxCommandStatus, val command: SandboxCommand? = null, val stepIndex: Long? = null,
    val unitId: String? = null, val code: String? = null, val errorPosition: Int? = null,
    val generated: Map<String, String> = emptyMap(), val failedEntry: Int? = null,
    val projectileIds: Map<String, Long> = emptyMap(), val credits: SandboxCreditChange? = null,
    val unitChange: SandboxUnitChange? = null,
    val affectedUnitIds: List<String> = emptyList(),
    val protectedSkippedCount: Int = 0,
    val protectedSkippedUnitIds: List<String> = emptyList(),
    val primitiveCommand: com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand? = null)

/** Local host capability, fixed before the match; ordinary player Actions never grant deployment. */
class OfflineSandboxHost internal constructor(
    input: Scenario,
    val deploymentEnabled: Boolean,
    val generation: Long,
    cameraCues: List<OfflineCameraCue>,
    movePlanningBudgetPerStep: Int?,
    restored: SimulationContext?,
) : AutoCloseable {
    constructor(
        input: Scenario, deploymentEnabled: Boolean = false, generation: Long = 1L,
        cameraCues: List<OfflineCameraCue> = emptyList(), movePlanningBudgetPerStep: Int? = null,
    ) : this(input, deploymentEnabled, generation, cameraCues, movePlanningBudgetPerStep, null)

    internal data class SeenRequest(val identity: Any, val receipt: SandboxCommandReceipt)

    init {
        require(generation > 0L)
        val localPlayers = input.players.filter { it.control == PlayerControl.LOCAL }.map { it.playerId }.toSet()
        fun mapPoint(worldId: String?, point: Position): Boolean {
            val map = if (worldId != null) (input.subWorld(worldId)?.map ?: return false) else input.map
            val width = map.widthTiles.toDouble() * map.tileWidth
            val height = map.heightTiles.toDouble() * map.tileHeight
            return MapBounds.contains(width, height, point, 0.0)
        }
        fun validZoom(zoom: Double?): Boolean = zoom == null || (zoom.isFinite() && zoom > 0.0)
        for (cue in cameraCues) {
            require(cue.stepIndex >= 0 && cue.playerId in localPlayers) { "Camera cue requires a step and local player" }
            val valid = when (val motion = cue.motion) {
                is OfflineCameraMotion.Locate -> mapPoint(motion.worldId, motion.center) && validZoom(motion.zoom)
                is OfflineCameraMotion.Pan -> mapPoint(motion.worldId, motion.center) && motion.durationTicks > 0 && validZoom(motion.zoom)
                is OfflineCameraMotion.Follow -> motion.unitId.isNotBlank() && validZoom(motion.zoom)
                OfflineCameraMotion.TargetUnavailable -> false
            }
            require(valid) { "Invalid camera cue at step ${cue.stepIndex}" }
        }
    }

    val context: SimulationContext = restored ?: when (val initialized = if (movePlanningBudgetPerStep != null) {
        SimulationContext(movePlanningBudgetPerStep = movePlanningBudgetPerStep).initialize(input)
    } else {
        SimulationContext.initialize(input)
    }) {
        is InitResult.Accepted -> initialized.context
        is InitResult.Rejected -> error("${initialized.error.code}: ${initialized.error.message}")
    }
    private val world = context.world
    private var closed = false
    internal val requests = linkedMapOf<Long, SeenRequest>()
    internal val pending = linkedMapOf<Long, Pair<SandboxCommandRequest, SandboxCommand>>()
    internal val pendingPrimitives = linkedMapOf<Long, Pair<SandboxCommandRequest, com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand>>()

    private val cameraSchedule = cameraCues.groupBy { it.playerId }
        .mapValues { (_, cues) -> ArrayDeque(cues.sortedBy { it.stepIndex }) }
    private var cameraStep = restored?.stepIndex ?: -1L
    private val lastConsumedRuntimeCueSeqByPlayer = HashMap<String, Long>()

    val highestRequestSequence: Long get() = requests.keys.maxOrNull() ?: 0L
    val queuedRequests: List<SandboxCommandRequest>
        get() = (pending.values.map { it.first } + pendingPrimitives.values.map { it.first }).sortedBy { it.sequence }

    fun hasPendingRuntimeCameraMotions(playerId: String): Boolean {
        if (closed || !context.isCurrentSandboxWorld(world)) return false
        val lastSeq = lastConsumedRuntimeCueSeqByPlayer[playerId] ?: 0L
        return context.runtimeCameraCuesFor(playerId, lastSeq).isNotEmpty()
    }

    fun takeCameraMotions(playerId: String): List<OfflineCameraMotion> {
        if (closed || !context.isCurrentSandboxWorld(world)) return emptyList()
        val rawMotions = ArrayList<OfflineCameraMotion>()
        val cues = cameraSchedule[playerId]
        if (cues != null) {
            while (cues.firstOrNull()?.stepIndex?.let { it <= cameraStep } == true) {
                rawMotions.add(cues.removeFirst().motion)
            }
        }
        val lastSeq = lastConsumedRuntimeCueSeqByPlayer[playerId] ?: 0L
        var maxSeq = lastSeq
        val runtimeCues = context.runtimeCameraCuesFor(playerId, lastSeq)
        for ((seq, cue) in runtimeCues) {
            if (seq > maxSeq) maxSeq = seq
            rawMotions.add(cue.motion)
        }
        if (maxSeq > lastSeq) {
            lastConsumedRuntimeCueSeqByPlayer[playerId] = maxSeq
        }
        if (rawMotions.isEmpty()) return emptyList()
        val visibleCache = HashMap<String, List<UnitObservation>>()
        fun isVisibleFollowTarget(motion: OfflineCameraMotion.Follow): Boolean {
            val targetWid = motion.worldId ?: context.rootScenario?.defaultWorldId ?: Scenario.DEFAULT_SUB_WORLD_ID
            val units = visibleCache.getOrPut(targetWid) {
                try {
                    context.observePlayer(world, playerId, targetWid).units
                } catch (_: Exception) {
                    emptyList()
                }
            }
            return units.any { it.unitId == motion.unitId && it.alive }
        }
        return rawMotions.map { motion ->
            if (motion is OfflineCameraMotion.Follow && !isVisibleFollowTarget(motion)) {
                OfflineCameraMotion.TargetUnavailable
            } else {
                motion
            }
        }
    }

    fun submit(input: SandboxCommandRequest): SandboxCommandReceipt {
        fun rejected(code: String, position: Int? = null) = SandboxCommandReceipt(input.sequence, input.generation,
            input.world.id, SandboxCommandStatus.REJECTED, code = code, errorPosition = position)
        if (closed || !context.isCurrentSandboxWorld(world)) return rejected("closed")
        if (input.world !== world || input.generation != generation) return rejected("stale-world")
        if (context.readOnlyInput) return rejected("replay-readonly")
        if (!deploymentEnabled) return rejected("deployment-disabled")
        if (input.sequence <= 0L) return rejected("invalid-request-sequence")
        val oversized = (input.batch?.entries?.size ?: 0) > SandboxCommands.MAX_BATCH_SIZE ||
            (input.projectiles?.entries?.size ?: 0) > SandboxCommands.MAX_BATCH_SIZE
        val previous = requests[input.sequence]
        if (previous == null && requests.size >= 1024) return rejected("command-limit")
        if (oversized) {
            if (previous?.identity is SandboxCommandRequest) return rejected("request-conflict")
            val identity = oversizedFingerprint(input)
            if (previous != null) return if (previous.identity == identity) previous.receipt else rejected("request-conflict")
            return rejected("invalid-batch-size").also { requests[input.sequence] = SeenRequest(identity, it) }
        }
        if (previous != null) return if (previous.identity == input) previous.receipt else rejected("request-conflict")
        if (listOf(input.batch != null, input.projectiles != null, input.text.isNotEmpty()).count { it } > 1)
            return rejected("mixed-command-request")
        val request = input.copy(
            batch = input.batch?.let { SandboxCommand.SpawnBatch(immutable(it.entries)) },
            projectiles = input.projectiles?.let { SandboxCommand.ProjectileBatch(immutable(it.entries)) })
        fun retain(result: SandboxCommandReceipt): SandboxCommandReceipt {
            requests[request.sequence] = SeenRequest(request, result)
            return result
        }
        val parsedPrimitive = when {
            request.batch != null -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Parsed(
                com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.SpawnBatch(request.batch),
            )
            request.projectiles != null -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Parsed(
                com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.ProjectileBatch(request.projectiles),
            )
            else -> com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser.parse(request.text, requireLeadingSlash = true)
        }
        if (parsedPrimitive is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Rejected) {
            val result = rejected(parsedPrimitive.code, parsedPrimitive.position).copy(failedEntry = parsedPrimitive.failedEntry)
            // Do not retain arbitrarily large caller strings in the bounded local request ledger.
            return if (request.text.length <= 512) retain(result) else result
        }
        val primitive = (parsedPrimitive as com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParseResult.Parsed).command.let {
            if (it is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.SpawnBatch) {
                com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.SpawnBatch(
                    SandboxCommand.SpawnBatch(Collections.unmodifiableList(it.legacy.entries)),
                )
            } else it
        }
        val legacyCommand = SandboxCommands.toLegacySandboxCommandOrNull(primitive)
        if (primitive is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Spawn) {
            context.validatePrimitiveSpawn(
                primitive,
                request.generation,
                request.sequence,
                request.defaultSubWorldId,
            )?.let {
                return retain(rejected(it.code).copy(command = legacyCommand, primitiveCommand = primitive))
            }
        }
        val aliases = when (primitive) {
            is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.SpawnBatch -> primitive.legacy.entries.map { it.alias }
            is com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.ProjectileBatch -> primitive.legacy.entries.map { it.alias }
            else -> null
        }
        if (aliases != null) {
            if (aliases.isEmpty() || aliases.size > SandboxCommands.MAX_BATCH_SIZE)
                return retain(rejected("invalid-batch-size"))
            val seen = mutableSetOf<String>()
            for ((index, alias) in aliases.withIndex()) {
                if (!SandboxCommands.validAlias(alias) || !seen.add(alias))
                    return retain(rejected("invalid-or-duplicate-alias").copy(failedEntry = index))
            }
        }
        val isHelp = primitive == com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand.Help
        val receipt = SandboxCommandReceipt(
            request.sequence,
            generation,
            world.id,
            if (isHelp) SandboxCommandStatus.HELP else SandboxCommandStatus.QUEUED,
            command = legacyCommand,
            primitiveCommand = primitive,
        )
        requests[request.sequence] = SeenRequest(request, receipt)
        if (!isHelp) {
            if (legacyCommand != null) {
                pending[request.sequence] = request to legacyCommand
            } else {
                pendingPrimitives[request.sequence] = request to primitive
            }
        }
        if (receipt.status == SandboxCommandStatus.QUEUED) context.externalRecorder?.queued(request)
        return receipt
    }

    private fun oversizedFingerprint(request: SandboxCommandRequest): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun field(value: String) {
            digest.update(value.length.toString().encodeToByteArray())
            digest.update(':'.code.toByte())
            for (character in value) {
                digest.update((character.code ushr 8).toByte())
                digest.update(character.code.toByte())
            }
        }
        field(request.text)
        field(request.batch?.entries?.size?.toString().orEmpty())
        for ((alias, spawn) in request.batch?.entries.orEmpty()) {
            field(alias)
            field(spawn.typeId)
            field(spawn.ownerPlayerId)
            field(spawn.position.x.toBits().toString())
            field(spawn.position.y.toBits().toString())
            field(spawn.heading.toBits().toString())
            field(spawn.state.name)
        }
        field(request.projectiles?.entries?.size?.toString().orEmpty())
        for (entry in request.projectiles?.entries.orEmpty()) {
            field(entry.alias)
            field(entry.sourceUnitId)
            field(entry.targetUnitId)
            field(entry.weapon.orEmpty())
            field((entry.weapon != null).toString())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun receipt(sequence: Long): SandboxCommandReceipt? = requests[sequence]?.receipt

    fun projectileEvidence(ids: Set<Long>): List<SandboxProjectileEvidence> =
        if (closed || !deploymentEnabled || ids.isEmpty()) emptyList() else context.sandboxProjectileEvidence(ids)

    fun advance(step: Step, materializeObservation: Boolean = true): Observation {
        check(!closed && context.isCurrentSandboxWorld(world)) { "Local sandbox host is closed" }
        val combined = buildList<Triple<SandboxCommandRequest, SandboxCommand?, com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand>> {
            for ((req, cmd) in pending.values) {
                add(Triple(req, cmd, SandboxCommands.toWorldPrimitive(cmd)))
            }
            for ((req, prim) in pendingPrimitives.values) {
                add(Triple(req, null, prim))
            }
            sortBy { it.first.sequence }
        }
        val (observation, applied) = context.advanceSandboxPrimitives(step, combined, materializeObservation)
        // Publish deduplication results only after the entire real simulation step committed.
        for (result in applied) {
            requests[result.sequence] = requests.getValue(result.sequence).copy(receipt = result)
            pending.remove(result.sequence)
            pendingPrimitives.remove(result.sequence)
        }
        cameraStep = observation.stepIndex
        return observation
    }

    override fun close() {
        if (closed) return
        closed = true
        pending.clear()
        pendingPrimitives.clear()
        context.close()
    }
}
