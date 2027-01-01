package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.content.LoadedMapPackage
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * In-memory hot checkpoint snapshot captured at committed replay step boundaries (`@900` steps)
 * so timeline scrubbing avoids re-running from distant persistent `14,400`-step file anchors.
 */
class ReplayHotAnchor internal constructor(
    val step: Long,
    internal val offset: Int,
    private val compressed: ByteArray,
    internal val rawSize: Int,
) {
    internal val compressedSize get() = compressed.size

    internal fun open(): InflaterInputStream {
        require(rawSize in 1..MAX_HOT_BYTES)
        return object : InflaterInputStream(compressed.inputStream()) {
            private var remaining = rawSize
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = super.read(b, off, minOf(len, remaining + 1))
                require(count <= remaining && (count >= 0 || remaining == 0)) { "Invalid hot checkpoint size" }
                if (count > 0) remaining -= count
                return count
            }
        }
    }
}

// Same expansion ceiling as a saved match. Oversized checkpoints simply skip the RAM cache.
private const val MAX_HOT_BYTES = 256 shl 20

/** targetStep is inclusive. By default run a fresh opening, or resume the original save boundary. */
class ReplayDriver private constructor(
    val tape: ReplayTape,
    private val map: MapDefinition,
    private val subWorldMaps: Map<String, MapDefinition>,
    private val defaultWorldId: String,
    private val expectedTerrainHash: String,
    private val definitions: Map<String, UnitDefinition>,
    targetStep: Long,
    private val compiledScript: com.rustedwarfare.reforge.core.sim.script.CompiledMapScript? = null,
    private val scriptEntry: String? = null,
    private val scriptSources: Map<String, String> = emptyMap(),
    hotAnchors: Collection<ReplayHotAnchor> = emptyList(),
    collectHotAnchorInterval: Long = 0L,
    collectHotAnchorCapacity: Int = 6,
) : AutoCloseable {
    constructor(
        tape: ReplayTape,
        map: MapDefinition,
        definitions: Map<String, UnitDefinition>,
        targetStep: Long = if (tape.initial.isEmpty()) tape.anchors.first().step else -1L,
    ) : this(
        tape = tape,
        map = map,
        subWorldMaps = emptyMap(),
        defaultWorldId = Scenario.DEFAULT_SUB_WORLD_ID,
        expectedTerrainHash = replayMapHash(map),
        definitions = definitions,
        targetStep = targetStep,
    )

    constructor(
        tape: ReplayTape,
        mapPackage: LoadedMapPackage,
        definitions: Map<String, UnitDefinition>,
        targetStep: Long = if (tape.initial.isEmpty()) tape.anchors.first().step else -1L,
    ) : this(
        tape = tape,
        map = mapPackage.defaultSubWorld.map,
        subWorldMaps = mapPackage.worlds.associate { it.id to it.map },
        defaultWorldId = mapPackage.defaultWorldId,
        expectedTerrainHash = replayMapPackageHash(mapPackage),
        definitions = definitions,
        targetStep = targetStep,
        compiledScript = mapPackage.compiledScript,
        scriptEntry = mapPackage.entryScript,
        scriptSources = mapPackage.scripts,
    )

    constructor(
        tape: ReplayTape,
        subWorldMaps: Map<String, MapDefinition>,
        defaultWorldId: String,
        definitions: Map<String, UnitDefinition>,
        wakeOnEnterByWorld: Map<String, Boolean> = emptyMap(),
        targetStep: Long = if (tape.initial.isEmpty()) tape.anchors.first().step else -1L,
        entryScript: String? = null,
        scriptSources: Map<String, String> = emptyMap(),
        compiledScript: com.rustedwarfare.reforge.core.sim.script.CompiledMapScript? = null,
        initiallySelectable: Map<String, Boolean> = emptyMap(),
    ) : this(
        tape = tape,
        map = subWorldMaps.getValue(defaultWorldId),
        subWorldMaps = subWorldMaps,
        defaultWorldId = defaultWorldId,
        expectedTerrainHash = replaySubWorldsHash(
            subWorlds = subWorldMaps,
            defaultWorldId = defaultWorldId,
            wakeOnEnterByWorld = wakeOnEnterByWorld,
            initiallySelectable = initiallySelectable,
            entryScript = entryScript,
            scripts = scriptSources,
            compiledScriptHash = compiledScript?.contentHash,
        ),
        definitions = definitions,
        targetStep = targetStep,
        compiledScript = compiledScript,
        scriptEntry = entryScript,
        scriptSources = scriptSources,
    )

    val host: OfflineSandboxHost
    val scenario get() = requireNotNull(host.context.rootScenario)
    val currentStep get() = if (host.context.hasAdvanced) host.context.stepIndex else -1L
    val nextStep get() = if (host.context.hasAdvanced) host.context.stepIndex + 1 else 0L
    val lastStep get() = tape.lastStep
    val ended get() = nextStep > tape.lastStep
    val restoredFromHotAnchorStep: Long?
    val isFailed: Boolean get() = failed
    private val catchupCapturedAnchors = ArrayDeque<ReplayHotAnchor>()
    val capturedHotAnchors: List<ReplayHotAnchor> get() = catchupCapturedAnchors.toList()

    /**
     * Atomically drains and returns all hot anchors collected during catch-up so ownership
     * transfers to the caller's bounded cache without retaining duplicate snapshots in this driver.
     */
    fun drainCapturedHotAnchors(): List<ReplayHotAnchor> {
        if (catchupCapturedAnchors.isEmpty()) return emptyList()
        val drained = catchupCapturedAnchors.toList()
        catchupCapturedAnchors.clear()
        return drained
    }
    private var failed = false
    private var cursor = 0
    private val replayGroups = ArrayList<GroupMoveRequest>()

    private fun isSafeAnchorOffset(step: Long, offset: Int): Boolean =
        !(tape.frames.getOrNull(offset - 1)?.step == step &&
            tape.frames.getOrNull(offset)?.step == step)

    init {
        require(targetStep in -1..tape.lastStep)
        require(tape.terrainHash == expectedTerrainHash) { "Replay terrain mismatch" }
        // A slowdown can be sampled between two input events without an intervening tick.
        // The group reference table is scoped to the whole step. Replay such a step intact
        // from the preceding boundary to preserve identity with the already queued orders.
        val fileAnchor = tape.anchors.lastOrNull {
            it.step <= targetStep && isSafeAnchorOffset(it.step, it.offset)
        }
        val hotAnchor = hotAnchors
            .filter { it.step <= targetStep && isSafeAnchorOffset(it.step, it.offset) }
            .maxByOrNull { it.step }
        val useHot = hotAnchor != null && (fileAnchor == null || hotAnchor.step >= fileAnchor.step)
        restoredFromHotAnchorStep = if (useHot) hotAnchor.step else null
        host = checkedReplay {
            when {
                useHot -> restoreHot(hotAnchor)
                fileAnchor != null -> restore(fileAnchor)
                else -> fresh()
            }
        }
        try {
            host.context.isReplayWorld = true
            if (ended) applyInputs(tape.lastStep)
            val existingHotSteps = if (collectHotAnchorInterval > 0L && hotAnchors.isNotEmpty()) {
                hotAnchors.mapTo(HashSet()) { it.step }
            } else {
                emptySet()
            }
            catchUpStepsTo(targetStep) { committedStep ->
                if (collectHotAnchorInterval > 0L &&
                    collectHotAnchorCapacity > 0 &&
                    committedStep >= 0L &&
                    (committedStep + 1L) % collectHotAnchorInterval == 0L &&
                    committedStep !in existingHotSteps
                ) {
                    val anchor = captureHotAnchor()
                    if (anchor != null) {
                        catchupCapturedAnchors.addLast(anchor)
                        while (catchupCapturedAnchors.size > collectHotAnchorCapacity) {
                            catchupCapturedAnchors.removeFirst()
                        }
                    }
                }
            }
        } catch (failure: Throwable) {
            catchupCapturedAnchors.clear()
            close()
            throw failure
        }
    }

    /**
     * Captures a lightweight in-memory hot checkpoint at the current committed step boundary so
     * subsequent seeks can restore directly from RAM without decoding the persistent file anchor.
     */
    fun captureHotAnchor(): ReplayHotAnchor? {
        if (failed || !host.context.hasAdvanced) return null
        val step = host.context.stepIndex
        if (!isSafeAnchorOffset(step, cursor)) return null
        val bytes = ByteArrayOutputStream()
        val codec = Deflater(Deflater.BEST_SPEED)
        try {
            val count = DataOutputStream(DeflaterOutputStream(bytes, codec, 65536).buffered(65536)).use {
                CheckpointWriter(it).writeWorld(host.context, host = host.replaySnapshot())
                it.size()
            }
            if (count !in 1..MAX_HOT_BYTES) return null
            return ReplayHotAnchor(step, cursor, bytes.toByteArray(), count)
        } finally {
            codec.end()
        }
    }

    /**
     * Opens a sibling [ReplayDriver] positioned at [targetStep] (inclusive), automatically picking
     * the closest preceding anchor from the union of persistent file anchors and [hotAnchors].
     * Intermediate catch-up ticks run with `materializeObservation = false` and optionally collect
     * crossed hot anchors into a bounded staging queue.
     */
    @JvmOverloads
    fun reopenAt(
        targetStep: Long,
        hotAnchors: Collection<ReplayHotAnchor> = emptyList(),
        collectHotAnchorInterval: Long = 0L,
        collectHotAnchorCapacity: Int = 6,
    ): ReplayDriver = try {
        ReplayDriver(
            tape = tape,
            map = map,
            subWorldMaps = subWorldMaps,
            defaultWorldId = defaultWorldId,
            expectedTerrainHash = expectedTerrainHash,
            definitions = definitions,
            targetStep = targetStep,
            compiledScript = compiledScript,
            scriptEntry = scriptEntry,
            scriptSources = scriptSources,
            hotAnchors = hotAnchors,
            collectHotAnchorInterval = collectHotAnchorInterval,
            collectHotAnchorCapacity = collectHotAnchorCapacity,
        )
    } catch (failure: ReplayFailure) {
        throw failure
    } catch (failure: Exception) {
        throw ReplayFailure(targetStep.coerceAtLeast(0L), failure)
    }

    /**
     * Advances this driver forward in-place to [targetStep] (inclusive) with zero redundant
     * intermediate observation materializations, invoking [onCommittedStep] after each tick so the
     * caller can record crossed `900`-step hot anchors along the way.
     */
    fun fastForwardTo(targetStep: Long, onCommittedStep: ((Long) -> Unit)? = null) {
        require(targetStep in currentStep..tape.lastStep) {
            "Forward seek target $targetStep outside [$currentStep, ${tape.lastStep}]"
        }
        catchUpStepsTo(targetStep, onCommittedStep)
    }

    private fun catchUpStepsTo(targetStep: Long, onCommittedStep: ((Long) -> Unit)? = null) {
        while (nextStep <= targetStep) {
            val isTarget = nextStep == targetStep
            advance(materializeObservation = isTarget)
            onCommittedStep?.invoke(host.context.stepIndex)
        }
    }

    private fun fresh(): OfflineSandboxHost {
        var pending: SimulationContext? = null
        try {
            return tape.initial.unpack {
                val budget = int().also { require(it > 0) }
                with(StateReader(this, map, definitions, subWorldMaps, compiledScript, scriptEntry, scriptSources)) {
                    val input = readScenario()
                    val ctx = SimulationContext(movePlanningBudgetPerStep = budget)
                    pending = ctx
                    require(ctx.initialize(input) is InitResult.Accepted)
                    readOrders(ctx)
                    readSeats(ctx.aiSession) { null }
                    readCustomState(ctx.currentStepState, input)
                    readHost(ctx)
                }
            }.also { pending = null }
        } finally {
            pending?.close()
        }
    }

    private fun restoreHot(anchor: ReplayHotAnchor): OfflineSandboxHost {
        var pending: RestoredMatch? = null
        try {
            val restored = anchor.open().unpack {
                val r = readWorldInternal(
                    primaryMap = map,
                    subWorldMaps = subWorldMaps,
                    definitions = definitions,
                    kinematics = null,
                    plugins = { null },
                    compiledScript = compiledScript,
                    scriptEntry = scriptEntry,
                    scriptSources = scriptSources,
                )
                r.also { pending = it }
            }
            require(restored.nextStep == anchor.step + 1)
            cursor = anchor.offset
            return requireNotNull(restored.host).also { pending = null }
        } finally {
            pending?.context?.close()
        }
    }

    private fun restore(anchor: Anchor): OfflineSandboxHost {
        val (header, payload) = SaveEnvelope.verify(anchor.save.inputStream(), anchor.save.size.toLong(), "slot-1", true)
        require(header.stepIndex == anchor.step && header.mapId == tape.identity.mapId &&
            header.engineVersion == tape.identity.engineVersion && header.contentDigestSha256 == tape.identity.contentHash)
        var pending: RestoredMatch? = null
        try {
            val restored = SaveEnvelope.decode(requireNotNull(payload)) {
                val r = readWorldInternal(
                    primaryMap = map,
                    subWorldMaps = subWorldMaps,
                    definitions = definitions,
                    kinematics = null,
                    plugins = { null },
                    compiledScript = compiledScript,
                    scriptEntry = scriptEntry,
                    scriptSources = scriptSources,
                )
                r.also { pending = it }
            }
            require(restored.nextStep == anchor.step + 1)
            cursor = anchor.offset
            return requireNotNull(restored.host).also { pending = null }
        } finally {
            pending?.context?.close()
        }
    }

    fun advance(materializeObservation: Boolean = true): Observation {
        check(!failed && !ended) { "Replay stopped" }
        val next = nextStep
        try {
            applyInputs(next - 1)
            val frame = host.advance(Step(next, 1.0, "sim-tick"), materializeObservation)
            if (!ended || cursor == tape.frames.size) return frame
            // Immediate orders such as surrender can end a game without another simulation tick.
            applyInputs(next)
            return if (materializeObservation) host.context.observe() else frame
        } catch (failure: Exception) {
            failed = true
            throw ReplayFailure(next, failure)
        }
    }

    private fun applyInputs(step: Long) {
        replayGroups.clear()
        while (cursor < tape.frames.size && tape.frames[cursor].step == step) {
            feed(tape.frames[cursor])
            cursor++
        }
    }

    private fun feed(frame: ReplayFrame) {
        val ctx = host.context
        ctx.feedingReplay = true
        try {
            frame.payload.unpack {
                val reader = StateReader(this, map, definitions, subWorldMaps).also { it.world = ctx.world }
                when (frame.kind) {
                    "sandbox" -> {
                        require(frame.seat == "host")
                        require(host.submit(reader.readSandboxCommandRequest()).status == SandboxCommandStatus.QUEUED)
                    }
                    "cohort" -> reader.applyBatch(frame.seat)
                    else -> {
                        val expectedError = string()
                        // Preserve the rejection path without granting a foreign input local authority.
                        reader.world = if (boolean()) WorldHandle("foreign") else ctx.world
                        val action = reader.readBody(frame.kind)
                        require(action.actorPlayerId.replaySeat() == frame.seat)
                        val group = reader.optional {
                            val index = int()
                            if (index == replayGroups.size) {
                                reader.world = if (boolean()) WorldHandle("foreign") else ctx.world
                                replayGroups.add(reader.readGroupMoveRequest())
                            }
                            require(index in replayGroups.indices)
                            replayGroups[index]
                        }
                        val result = ctx.submitRecorded(action, group)
                        require((result as? ActionResult.Rejected)?.error?.code.orEmpty() == expectedError) {
                            "Replay action result mismatch at ${frame.step}"
                        }
                    }
                }
            }
        } finally {
            ctx.feedingReplay = false
        }
    }

    private fun StateReader.applyBatch(seat: String) {
        val group = optional { readGroupMoveRequest() }
        val expected = ArrayList<Boolean>()
        val actions = stream.list {
            val kind = string()
            val body = boundedBytes(4 shl 20)
            expected.add(boolean())
            body.unpack { StateReader(this, map, definitions, subWorldMaps).apply { world = host.context.world }.readBody(kind) }
        }
        require(actions.isNotEmpty() && actions.first().actorPlayerId.replaySeat() == seat &&
            actions.all { it.actorPlayerId == actions.first().actorPlayerId })
        val results = host.context.submitCohortBatch(actions, group)
        require(expected == results.map { it is ActionResult.Accepted })
    }

    override fun close() {
        catchupCapturedAnchors.clear()
        host.close()
    }
}

class ReplayFailure(step: Long, cause: Exception) : IllegalArgumentException("Invalid replay at step $step", cause)
