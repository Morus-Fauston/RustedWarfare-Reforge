package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.*
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.TextDisplayLimits
import java.util.Collections

internal data class DisplayBinding(
    val world: String,
    val unit: UnitReference?,
    val audience: AudienceSpec,
    val fog: Boolean,
    val display: TacticalDisplay,
) {
    val text get() = display.shape == "text"
}

internal fun StepState.stage(id: String): StepState =
    if (activeSubWorldId == id) this else checkNotNull(subWorlds?.get(id)).state

/** Copy-on-write registry. Frozen unit references are remapped only at a successful transfer or restore. */
internal object MarkerDisplayState {
    const val LIMIT = 128
    private data class Anchor(
        val world: String, val point: Position, val unit: MutableUnit? = null,
        val width: Double = 0.0, val height: Double = 0.0,
    )

    private fun resolve(
        state: StepState, root: Scenario, world: String, target: String, region: Boolean, point: Position? = null,
    ): Anchor? {
        if (point != null) return Anchor(world, point)
        if (target.startsWith('@')) {
            val ref = WorldPrimitiveParser.parseObjectRef(target, true) ?: return null
            val result = WorldTargetSelector.resolveMapObject(root, ref, world) as? MapObjectResolveResult.Found ?: return null
            val obj = result.resolved.definition
            if (region && obj.kind != MapObjectKind.REGION) return null
            val bounds = obj.shape.bounds()
            val center = obj.shape.center()
            return Anchor(result.resolved.worldId, Position(center.x, center.y), width = bounds.maxX - bounds.minX,
                height = bounds.maxY - bounds.minY)
        }
        val unit = SubWorldStateMount.findUnit(state, target) ?: return null
        if (!unit.alive || unit.deathPending || unit.reclaimed) return null
        val size = unit.definition.displayRadius * 2.0
        return Anchor(unit.worldId, unit.position, unit, size, size)
    }

    private fun visible(state: StepState, root: Scenario, id: String, p: Position, viewer: String?, fog: Boolean, owner: String?): Boolean {
        val map = root.mapForWorld(id)
        val x = kotlin.math.floor(p.x / map.tileWidth).toInt()
        val y = kotlin.math.floor(p.y / map.tileHeight).toInt()
        if (x !in 0 until map.widthTiles || y !in 0 until map.heightTiles) return false
        val local = state.stage(id)
        if (local.playableZoneMask?.isPlayableCell(x, y) == false) return false
        return viewer == null || !fog || viewer == owner || root.automaticVision == null ||
            local.automaticVisionSnapshots?.get(viewer)?.contains(x, y) == true
    }

    fun play(context: SimulationContext, cmd: WorldPrimitiveCommand.Sound, step: Long, defaultWorld: String?): WorldPrimitiveReceipt {
        fun reject(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, cmd, step, code = code)
        val state = context.currentStepState
        val root = checkNotNull(context.rootScenario)
        val anchor = cmd.at?.let {
            resolve(state, root, defaultWorld ?: root.defaultWorldId, it, false, cmd.point) ?: return reject("unknown-anchor")
        }
        if (anchor != null && (state.subWorlds?.get(anchor.world)?.frozen == true ||
                !visible(state, root, anchor.world, anchor.point, null, false, null))) return reject("inactive-anchor")
        if (anchor?.unit?.carriedBy != null) return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, cmd, step)
        val audience = linkedSetOf<String>()
        for (seat in root.players) {
            val id = seat.playerId
            if (state.dynamicRules.matchesAudience(root, cmd.audience, id)) audience.add(id)
        }
        if (audience.isNotEmpty() && cmd.volume > 0f) {
            state.pendingSoundTriggers += SoundTriggerObservation(cmd.event, anchor?.point ?: Position(0.0, 0.0),
                cmd.volume, recipients = Collections.unmodifiableSet(audience), worldId = anchor?.world)
        }
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, cmd, step)
    }

    /** The mailbox, scripts and playable-zone edits all precede the last vision pass. */
    fun authorizeSpatialSounds(candidate: CandidateStep, root: Scenario) {
        val state = candidate.state
        val pending = state.pendingSoundTriggers
        if (pending.isEmpty()) return
        val iterator = pending.listIterator()
        while (iterator.hasNext()) {
            val cue = iterator.next()
            val world = cue.worldId ?: continue
            val seats = cue.recipients ?: continue
            if (state.subWorlds?.get(world)?.frozen == true ||
                !visible(state, root, world, cue.position, null, false, null)) {
                iterator.remove()
                continue
            }
            val map = root.mapForWorld(world)
            val x = kotlin.math.floor(cue.position.x / map.tileWidth).toInt()
            val y = kotlin.math.floor(cue.position.y / map.tileHeight).toInt()
            val views = if (state.subWorlds == null) candidate.vision else candidate.stagedVisionForSubWorld(world)
            val allowed = seats.filterTo(linkedSetOf()) { id ->
                (!root.isMultiWorld || world in state.accessFor(root, id).labels) &&
                    (root.automaticVision == null || views?.get(id)?.contains(x, y) == true)
            }
            if (allowed.isEmpty()) iterator.remove()
            else if (allowed.size != seats.size) iterator.set(cue.copy(recipients = Collections.unmodifiableSet(allowed)))
        }
    }

    fun update(context: SimulationContext, cmd: WorldPrimitiveCommand.Display, step: Long, defaultWorld: String?): WorldPrimitiveReceipt {
        fun reject(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, cmd, step, code = code)
        val state = context.currentStepState
        val root = checkNotNull(context.rootScenario)
        val text = cmd.kind == "text"
        prune(state, step)
        if (cmd.target == null) {
            state.displays = state.displays.filterNot {
                // The verb has no world qualifier. A script must still be able to clear a migrated binding.
                it.text == text && (cmd.id == "*" || it.display.id == cmd.id)
            }
            return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, cmd, step)
        }
        val area = cmd.kind == "area"
        val target = resolve(state, root, defaultWorld ?: root.defaultWorldId, cmd.target, area) ?: return reject("unknown-anchor")
        val world = target.world
        if (!area && target.unit == null) return reject("expected-unit")
        if (state.subWorlds?.get(world)?.frozen == true) return reject("inactive-sub-world")
        val old = state.displays.filterNot { it.world == world && it.text == text && it.display.id == cmd.id }
        val count = old.count { it.world == world && it.text == text }
        if (count >= capacity(state, root, world, text)) return reject(if (text) "world-text-limit" else "marker-limit")
        if (text) TextDisplayLimits.validateTextBody(cmd.text)?.let { return reject(it) }
        val deadline = cmd.ttl?.let { if (step > Long.MAX_VALUE - it) return reject("invalid-ttl") else step + it }
        val spans = if (text) cmd.preParsedSpans ?: RichTextParser.parseLenient(cmd.text) else emptyList()
        val value = TacticalDisplay(cmd.id, target.unit?.unitId, target.point, target.width, target.height,
            cmd.shape, cmd.color, cmd.pulse, cmd.offscreen, cmd.minimap, immutable(spans), cmd.offsetY, deadline)
        val ref = target.unit?.let { state.stage(world).slots.reference(it) }
        state.displays = old + DisplayBinding(world, ref, cmd.audience, cmd.fog, value)
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, cmd, step)
    }

    private fun capacity(state: StepState, root: Scenario, world: String, text: Boolean): Int =
        if (!text) LIMIT else TextDisplayLimits.MAX_WORLD_TEXTS_PER_SUBWORLD -
            state.dynamicRules.worldTextTableFor(world).effectiveEntries(root.mapForWorld(world)).size

    fun prune(state: StepState, step: Long) {
        if (state.displays.isEmpty()) return
        fun expired(item: DisplayBinding): Boolean {
            if (item.display.expires?.let { step >= it } == true) return true
            val ref = item.unit ?: return false
            val target = ref.resolve(state.stage(item.world).slots) ?: return true
            return !target.alive || target.deathPending || target.reclaimed
        }
        if (state.displays.any(::expired)) state.displays = state.displays.filterNot(::expired)
    }

    fun project(context: SimulationContext, viewer: String?, world: String): List<TacticalDisplay> {
        val state = context.currentStepState
        if (state.displays.isEmpty()) return emptyList()
        val root = checkNotNull(context.rootScenario)
        return state.displays.mapNotNull { item ->
            if (item.world != world || !state.dynamicRules.matchesAudience(root, item.audience, viewer)) return@mapNotNull null
            val unit = item.unit?.resolve(state.slots)
            if (item.unit != null && (unit == null || !unit.alive || unit.deathPending || unit.reclaimed ||
                    unit.carriedBy != null)) return@mapNotNull null
            val position = unit?.position ?: item.display.position
            if (!visible(state, root, world, position, viewer, item.fog, unit?.ownerPlayerId)) return@mapNotNull null
            if (unit == null) item.display else {
                val diameter = unit.definition.displayRadius * 2.0
                item.display.copy(position = position, width = diameter, height = diameter)
            }
        }
    }

    fun canTransfer(state: StepState, root: Scenario, from: String, to: String, members: Set<String>): Boolean {
        if (state.displays.isEmpty() || from == to) return true
        val incoming = state.displays.filter { it.world == from && it.unit?.id in members }
        if (incoming.isEmpty()) return true
        val existing = state.displays.filter { it.world == to }
        if (incoming.any { a -> existing.any { b -> a.display.id == b.display.id && a.text == b.text } }) return false
        val total = existing + incoming
        val texts = total.count { it.text }
        return texts <= capacity(state, root, to, true) && total.size - texts <= LIMIT
    }

    fun transfer(state: StepState, from: String, to: String, members: Set<String>, src: StepState, dst: StepState) {
        if (state.displays.isEmpty()) return
        // Rebuilding either slot table changes handles even for units that stayed behind.
        state.displays = state.displays.mapNotNull { item ->
            val ref = item.unit ?: return@mapNotNull item
            if (item.world != from && item.world != to) return@mapNotNull item
            val destination = item.world == to || ref.id in members
            val local = if (destination) dst else src
            val unit = local.units[ref.id]?.takeIf { it.objectId == ref.objectId && it.alive } ?: return@mapNotNull null
            item.copy(world = if (destination) to else from, unit = local.slots.reference(unit))
        }
    }
}
