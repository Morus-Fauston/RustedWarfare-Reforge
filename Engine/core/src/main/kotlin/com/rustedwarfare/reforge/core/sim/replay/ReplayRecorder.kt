package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.io.ByteArrayOutputStream
import java.util.IdentityHashMap

// A rejected action may have a blank actor. Keep its exact value in the body.
internal fun String.replaySeat(): String = ifBlank { "unknown" }

internal fun replayMapHash(map: com.rustedwarfare.reforge.core.content.MapDefinition): String =
    packet { StateWriter(this).writeMapIdentity(map) }.unpack { string() }

/** The simulation owner calls committed once after the host commits, before UI follow-up orders. */
class ReplayRecorder(
    private val host: OfflineSandboxHost,
    private val identity: ReplayIdentity,
    private val interval: Int = 3600,
    private val seed: Long = requireNotNull(host.context.currentScenario).aiWorldSeed(),
    private val mode: SaveMatchMode = SaveMatchMode.SKIRMISH,
    launch: CheckpointWriter.() -> Unit = {},
) {
    private val ctx = host.context
    private val scenario = requireNotNull(ctx.currentScenario)
    private val terrainHash = replayMapHash(scenario.map)
    private val config = packet(launch)
    private val initial = if (ctx.hasAdvanced) byteArrayOf() else packet {
        int(ctx.movePlanningBudgetPerStep)
        with(StateWriter(this)) {
            writeScenario(scenario)
            writeOrders(ctx)
            writeSeats(ctx.aiSession)
            writeHost(host.replaySnapshot())
        }
    }
    private val frames = ArrayList<ReplayFrame>()
    private val anchors = ArrayList<Anchor>()
    private val replayGroups = IdentityHashMap<GroupMoveRequest, Int>()
    private var groupStep = Long.MIN_VALUE
    private var anchoredSlowdown = false
    private var anchorBytes = 0
    private val step get() = if (ctx.hasAdvanced) ctx.stepIndex else -1L

    init {
        require(interval > 0 && ctx.recorder == null && !ctx.isReplayWorld)
        if (ctx.hasAdvanced) mark()
        ctx.recorder = this
    }

    private fun record(seat: String, kind: String, write: StateWriter.() -> Unit) {
        val payload = packet {
            StateWriter(this).apply {
                world = ctx.world
                write()
            }
        }
        frames.add(ReplayFrame(step, seat, kind, payload))
    }

    // A rejected local order also increments revisions and can consume an action id.
    internal fun submitted(action: Action, plan: GroupMoveRequest?, result: ActionResult) {
        record(action.actorPlayerId.replaySeat(), action.kind()) {
            stream.string((result as? ActionResult.Rejected)?.error?.code.orEmpty())
            stream.boolean(action.world !== ctx.world)
            world = action.world
            writeBody(action)
            optional(plan) {
                if (groupStep != step) {
                    replayGroups.clear()
                    groupStep = step
                }
                val index = replayGroups[it]
                stream.int(index ?: replayGroups.size)
                if (index == null) {
                    replayGroups[it] = replayGroups.size
                    stream.boolean(it.world !== ctx.world)
                    world = it.world
                    writeGroupMoveRequest(it)
                }
            }
        }
    }

    internal fun queued(request: SandboxCommandRequest) {
        record("host", "sandbox") { writeSandboxCommandRequest(request) }
    }

    internal fun cohort(actions: List<Action>, plan: GroupMoveRequest?, results: List<ActionResult>) {
        // A cohort consumes one shared submission token, including partial rejection.
        record(actions.first().actorPlayerId.replaySeat(), "cohort") {
            optional(plan) { writeGroupMoveRequest(it) }
            stream.list(actions.indices.toList()) { i ->
                val action = actions[i]
                string(action.kind())
                val payload = packet { StateWriter(this).apply { world = ctx.world }.writeBody(action) }
                int(payload.size)
                block(payload, payload.size)
                boolean(results[i] is ActionResult.Accepted)
            }
        }
    }

    fun committed() {
        if ((ctx.stepIndex + 1) % interval == 0L) mark()
    }

    fun firstSlowdown() {
        if (!anchoredSlowdown && ctx.hasAdvanced) {
            mark()
            anchoredSlowdown = true
        }
    }

    private fun mark() {
        if (anchors.lastOrNull()?.step == step) return
        val header = SaveSlotHeader("slot-1", mode, identity.mapId, identity.mapId, step,
            ctx.simulationTime / 60.0, scenario.players.size.toString(), 0, identity.engineVersion, identity.contentHash, emptyList())
        val output = ByteArrayOutputStream()
        SaveEnvelope.write(output, header) { writeWorld(ctx, host = host.replaySnapshot()) }
        val bytes = output.toByteArray()
        // Leave room for commands on long sessions. Never drop the restored opening anchor.
        if (anchorBytes + bytes.size > 48 shl 20 && anchors.isNotEmpty()) return
        anchors.add(Anchor(step, frames.size, bytes))
        anchorBytes += bytes.size
    }

    fun snapshot(): ReplayTape {
        require(ctx.hasAdvanced)
        return ReplayTape(identity, terrainHash, seed, step, config, initial, frames.toList(), anchors.toList())
    }
}

/** Replay only needs pending jobs. In particular, never persist rejected console text. */
private fun OfflineSandboxHost.replaySnapshot(): OfflineSandboxHost {
    val copy = OfflineSandboxHost(requireNotNull(context.currentScenario), deploymentEnabled, generation, emptyList(), null, context)
    for (key in pending.keys) copy.requests[key] = requests.getValue(key)
    return copy
}
