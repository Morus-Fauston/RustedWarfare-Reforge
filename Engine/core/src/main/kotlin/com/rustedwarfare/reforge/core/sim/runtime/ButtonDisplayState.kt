package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.ButtonObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScriptButtonAction
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.primitives.AudienceSpec
import com.rustedwarfare.reforge.core.sim.primitives.MapObjectResolveResult
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveCommand
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveParser
import com.rustedwarfare.reforge.core.sim.primitives.WorldPrimitiveReceipt
import com.rustedwarfare.reforge.core.sim.primitives.WorldTargetSelector
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor
import java.util.Collections

internal data class ButtonBinding(
    val display: ButtonObservation,
    val audience: AudienceSpec,
    val worldId: String?,
    val objectId: Long?,
)

/** Authoritative registration, projection and click validation share a single target resolver. */
internal object ButtonDisplayState {
    const val LIMIT = 32

    fun update(context: SimulationContext, cmd: WorldPrimitiveCommand.Button, step: Long, defaultWorld: String?): WorldPrimitiveReceipt {
        fun reject(code: String) = WorldPrimitiveReceipt(SandboxCommandStatus.REJECTED, cmd, step, code = code)
        val state = context.currentStepState
        val root = checkNotNull(context.rootScenario)
        val entries = state.buttons.toMutableMap()
        if (cmd.operation == "screen" || cmd.operation == "world") {
            if (cmd.id !in entries && entries.size >= LIMIT) return reject("button-limit")
            var screen: ScreenTextAnchor? = null
            var position: Position? = null
            var unitId: String? = null
            var worldId: String? = null
            var objectId: Long? = null
            if (cmd.operation == "screen") {
                screen = ScreenTextAnchor.fromWireName(cmd.target) ?: return reject("invalid-anchor")
            } else if (cmd.target.startsWith('@')) {
                val ref = WorldPrimitiveParser.parseObjectRef(cmd.target, true) ?: return reject("invalid-object-ref")
                val result = WorldTargetSelector.resolveMapObject(root, ref, defaultWorld ?: root.defaultWorldId)
                if (result !is MapObjectResolveResult.Found) return reject("unknown-object")
                worldId = result.resolved.worldId
                val center = result.resolved.definition.shape.center()
                position = Position(center.x, center.y)
            } else {
                unitId = cmd.target
                val unit = SubWorldStateMount.findUnit(state, unitId) ?: return reject("unknown-unit")
                if (!unit.alive || unit.reclaimed || unit.deathPending) return reject("inactive-unit")
                worldId = unit.worldId
                objectId = unit.objectId
            }
            if (worldId != null && state.subWorlds?.get(worldId)?.frozen == true) return reject("inactive-sub-world")
            val display = ButtonObservation(cmd.id, screen, position, unitId,
                Collections.unmodifiableList((cmd.preParsedSpans ?: RichTextParser.parseLenient(cmd.text)).toList()),
                cmd.enabled, cmd.cooldown, 0L, null, cmd.hotkey, cmd.disabledHint)
            entries[cmd.id] = ButtonBinding(display, cmd.audience, worldId, objectId)
        } else {
            if (cmd.id != "*" && cmd.id !in entries) return reject("unknown-button")
            for ((id, entry) in state.buttons) {
                if (cmd.id != "*" && id != cmd.id) continue
                when (cmd.operation) {
                    "clear" -> entries.remove(id)
                    "enable", "disable" -> entries[id] = entry.copy(display = entry.display.copy(enabled = cmd.operation == "enable"))
                    else -> return reject("invalid-operation")
                }
            }
        }
        state.buttons = entries
        return WorldPrimitiveReceipt(SandboxCommandStatus.APPLIED, cmd, step)
    }

    fun project(context: SimulationContext, viewer: String?, worldId: String): List<ButtonObservation> {
        val state = context.currentStepState
        if (state.buttons.isEmpty()) return emptyList()
        val root = checkNotNull(context.rootScenario)
        return state.buttons.values.mapNotNull { resolve(state, root, it, viewer, worldId) }
    }

    private fun resolve(state: StepState, root: Scenario, entry: ButtonBinding, viewer: String?, worldId: String): ButtonObservation? {
        if (!state.dynamicRules.matchesAudience(root, entry.audience, viewer)) return null
        val display = entry.display
        if (display.anchor != null) return display
        val unit = display.unitId?.let { state.units[it] }
        if (display.unitId != null) {
            if (unit == null || !unit.alive || unit.reclaimed || unit.deathPending || unit.objectId != entry.objectId ||
                unit.carriedBy != null) return null
        } else if (worldId != entry.worldId) return null
        val point = unit?.position ?: display.position ?: return null
        val map = root.mapForWorld(worldId)
        val col = kotlin.math.floor(point.x / map.tileWidth).toInt()
        val row = kotlin.math.floor(point.y / map.tileHeight).toInt()
        if (col !in 0 until map.widthTiles || row !in 0 until map.heightTiles) return null
        if (state.playableZoneMask?.isPlayableCell(col, row) == false) return null
        if (viewer != null && root.automaticVision != null && unit?.ownerPlayerId != viewer &&
            state.automaticVisionSnapshots?.get(viewer)?.contains(col, row) != true) return null
        return display.copy(position = point)
    }

    fun error(context: SimulationContext, action: ScriptButtonAction, step: Long): String? {
        val state = context.currentStepState
        val root = checkNotNull(context.rootScenario)
        val entry = state.buttons[action.buttonId] ?: return "unknown-button"
        val worldId = action.worldId ?: root.defaultWorldId
        if (root.isMultiWorld && (worldId !in state.accessFor(root, action.actorPlayerId).labels ||
                state.subWorlds?.get(worldId)?.frozen == true)) return "unauthorized-sub-world"
        val button = resolve(state, root, entry, action.actorPlayerId, worldId) ?: return "button-unavailable"
        if (!button.enabled) return "button-disabled"
        if (step < button.cooldownUntilStep) return "button-cooldown"
        if (step > Long.MAX_VALUE - button.cooldownTicks) return "invalid-step"
        return null
    }

    fun execute(context: SimulationContext, action: ScriptButtonAction, step: Long?, controlled: Boolean): String? {
        if (!controlled || step != action.atStep) return "invalid-click"
        error(context, action, step)?.let { return it }
        accept(context.currentStepState, action, step)
        return null
    }

    private fun accept(state: StepState, action: ScriptButtonAction, step: Long) {
        val entry = state.buttons.getValue(action.buttonId)
        val display = entry.display.copy(lastClickStep = step, cooldownUntilStep = step + entry.display.cooldownTicks)
        state.buttons = state.buttons + (action.buttonId to entry.copy(display = display))
        state.buttonClicks = state.buttonClicks + action
    }
}
