package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.util.IdentityHashMap

// A rejected action may have a blank actor. Keep its exact value in the body.
internal fun String.replaySeat(): String = ifBlank { "unknown" }

internal fun replayMapHash(map: com.rustedwarfare.reforge.core.content.MapDefinition): String =
    map.authoritativeTerrainDigest()

internal fun replaySubWorldsHash(
    subWorlds: Map<String, com.rustedwarfare.reforge.core.content.MapDefinition>,
    defaultWorldId: String,
    wakeOnEnterByWorld: Map<String, Boolean> = emptyMap(),
    entryScript: String? = null,
    scripts: Map<String, String> = emptyMap(),
    compiledScriptHash: String? = null,
    initiallySelectable: Map<String, Boolean> = emptyMap(),
): String {
    val normEntry = entryScript?.replace('\\', '/')?.trim()?.takeIf { it.isNotEmpty() }
    val hasScripts = normEntry != null || scripts.isNotEmpty() || !compiledScriptHash.isNullOrBlank()
    if (!hasScripts && subWorlds.size == 1) {
        val (wid, map) = subWorlds.entries.first()
        if (wid == Scenario.DEFAULT_SUB_WORLD_ID && defaultWorldId == Scenario.DEFAULT_SUB_WORLD_ID &&
            wakeOnEnterByWorld[wid] != true
        ) {
            return map.authoritativeTerrainDigest()
        }
    }
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val payload = packet {
        string("RWRE-MAP-CONTENT-V2")
        string(defaultWorldId)
        list(subWorlds.entries.toList()) { (wid, map) ->
            string(wid)
            boolean(wakeOnEnterByWorld[wid] == true)
            boolean(initiallySelectable[wid] != false)
            string(map.authoritativeTerrainDigest())
        }
        // Sorted scripts/**/*.rwcmd (+ *.rwh) + normalized entryScript authoritative hash slot (`ENG-P040-006`).
        if (!hasScripts) {
            int(0)
        } else {
            val sortedScripts = scripts.entries
                .map { (k, v) -> k.replace('\\', '/').trim() to v }
                .sortedBy { it.first }
            int(
                sortedScripts.size +
                    (if (normEntry != null) 1 else 0) +
                    (if (sortedScripts.isEmpty() && !compiledScriptHash.isNullOrBlank()) 1 else 0),
            )
            if (normEntry != null) {
                string("__entryScript__")
                string(normEntry)
            }
            val sha = java.security.MessageDigest.getInstance("SHA-256")
            for ((path, content) in sortedScripts) {
                string(path)
                val h = sha.digest(content.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                string(h)
            }
            if (sortedScripts.isEmpty() && !compiledScriptHash.isNullOrBlank()) {
                string("__compiledHash__")
                string(compiledScriptHash)
            }
        }
    }
    return digest.digest(payload).joinToString("") { "%02x".format(it) }
}

internal fun replayMapPackageHash(pkg: com.rustedwarfare.reforge.core.content.LoadedMapPackage): String {
    val maps = LinkedHashMap<String, com.rustedwarfare.reforge.core.content.MapDefinition>(pkg.worlds.size * 2)
    val wakes = LinkedHashMap<String, Boolean>(pkg.worlds.size * 2)
    for (w in pkg.worlds) {
        maps[w.id] = w.map
        wakes[w.id] = w.wakeOnEnter
    }
    return replaySubWorldsHash(
        subWorlds = maps,
        defaultWorldId = pkg.defaultWorldId,
        wakeOnEnterByWorld = wakes,
        initiallySelectable = pkg.worlds.associate { it.id to it.initiallySelectable },
        entryScript = pkg.entryScript,
        scripts = pkg.scripts,
        compiledScriptHash = pkg.compiledScript?.contentHash,
    )
}

internal fun replayScenarioMapHash(scenario: Scenario): String {
    val hasScripts = scenario.scriptEntry != null || scenario.scriptSources.isNotEmpty() || scenario.compiledScript != null
    if (!hasScripts && !scenario.isMultiWorld && scenario.defaultWorldId == Scenario.DEFAULT_SUB_WORLD_ID &&
        scenario.subWorlds.firstOrNull()?.wakeOnEnter != true
    ) {
        return scenario.map.authoritativeTerrainDigest()
    }
    val effective = scenario.effectiveSubWorlds()
    val maps = LinkedHashMap<String, com.rustedwarfare.reforge.core.content.MapDefinition>(effective.size * 2)
    val wakes = LinkedHashMap<String, Boolean>(effective.size * 2)
    for (sw in effective) {
        maps[sw.worldId] = sw.map
        wakes[sw.worldId] = sw.wakeOnEnter
    }
    return replaySubWorldsHash(
        subWorlds = maps,
        defaultWorldId = scenario.defaultWorldId,
        wakeOnEnterByWorld = wakes,
        initiallySelectable = effective.associate { it.worldId to it.initiallySelectable },
        entryScript = scenario.scriptEntry,
        scripts = scenario.scriptSources,
        compiledScriptHash = scenario.compiledScript?.contentHash,
    )
}

/** The simulation owner calls committed once after the host commits, before UI follow-up orders. */
class ReplayRecorder(
    private val host: OfflineSandboxHost,
    private val identity: ReplayIdentity,
    private val interval: Int = DEFAULT_INTERVAL,
    private val seed: Long = requireNotNull(host.context.rootScenario).aiWorldSeed(),
    private val mode: SaveMatchMode = SaveMatchMode.SKIRMISH,
    launch: CheckpointWriter.() -> Unit = {},
) {
    companion object {
        const val DEFAULT_INTERVAL = 14_400
    }

    private val ctx = host.context
    private val scenario = requireNotNull(ctx.rootScenario)
    private val terrainHash = replayScenarioMapHash(scenario)
    private val config = packet(launch)
    private val initial = if (ctx.hasAdvanced) byteArrayOf() else packet {
        int(ctx.movePlanningBudgetPerStep)
        with(StateWriter(this)) {
            writeScenario(scenario)
            writeOrders(ctx)
            writeSeats(ctx.aiSession)
            writeCustomState(ctx.currentStepState, scenario)
            writeHost(host.replaySnapshot())
        }
    }
    private val frames = ArrayList<ReplayFrame>()
    private val anchors = ArrayList<Anchor>()
    private val replayGroups = IdentityHashMap<GroupMoveRequest, Int>()
    private var groupStep = Long.MIN_VALUE
    private var anchorBytes = 0
    private val anchorBuffer by lazy(LazyThreadSafetyMode.NONE) { SaveEnvelope.AnchorBuffer() }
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

    private fun mark() {
        if (anchors.lastOrNull()?.step == step) return
        val header = SaveSlotHeader("slot-1", mode, identity.mapId, identity.mapId, step,
            ctx.simulationTime / 60.0, scenario.players.size.toString(), 0, identity.engineVersion, identity.contentHash, emptyList())
        val bytes = anchorBuffer.encode(header) { writeWorld(ctx, host = host.replaySnapshot()) }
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
internal fun OfflineSandboxHost.replaySnapshot(): OfflineSandboxHost {
    val copy = OfflineSandboxHost(requireNotNull(context.rootScenario), deploymentEnabled, generation, emptyList(), null, context)
    for (key in pending.keys) copy.requests[key] = requests.getValue(key)
    for (key in pendingPrimitives.keys) copy.requests[key] = requests.getValue(key)
    return copy
}
