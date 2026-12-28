package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.TacticalDisplay
import com.rustedwarfare.reforge.core.sim.immutable
import com.rustedwarfare.reforge.core.sim.runtime.DisplayBinding
import com.rustedwarfare.reforge.core.sim.runtime.MarkerDisplayState
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.reference
import com.rustedwarfare.reforge.core.sim.runtime.stage
import com.rustedwarfare.reforge.core.sim.text.TextDisplayLimits

internal fun StateWriter.writeDisplays(state: StepState) {
    stream.list(state.displays) { item ->
        val d = item.display
        string(item.world)
        string(d.id)
        optional(item.unit) { ref ->
            string(ref.id)
            optional(ref.objectId) { long(it) }
        }
        writeAudienceSpec(item.audience)
        boolean(item.fog)
        writePosition(d.position)
        double(d.width)
        double(d.height)
        string(d.shape)
        int(d.color)
        boolean(d.pulse)
        boolean(d.offscreen)
        string(d.minimap)
        writeStyledSpans(d.spans)
        double(d.offsetY)
        optional(d.expires) { long(it) }
    }
}

internal fun StateReader.readDisplays(state: StepState, root: Scenario) {
    val keys = hashSetOf<Triple<String, Boolean, String>>()
    state.displays = stream.list {
        val world = string().also { require(root.subWorld(it) != null && state.subWorlds?.get(it)?.destroyed != true) }
        val id = string().also { require(it.isNotBlank()) }
        val ref = optional {
            val local = state.stage(world)
            val unit = local.units.getValue(string())
            require(unit.alive && unit.objectId == optional { long() })
            local.slots.reference(unit)
        }
        val audience = readAudienceSpec()
        val fog = boolean()
        val value = TacticalDisplay(id, ref?.id, readPosition(), double(), double(), string(), int(), boolean(),
            boolean(), string(), immutable(readStyledSpans()), double(), optional { long() })
        require(value.width.isFinite() && value.height.isFinite() && value.offsetY.isFinite())
        require(value.shape in setOf("rect", "circle") || ref != null && value.shape in setOf("arrow", "text"))
        require(value.minimap in setOf("none", "pulse", "icon"))
        require(keys.add(Triple(world, value.shape == "text", id)))
        DisplayBinding(world, ref, audience, fog, value)
    }
    for ((id, items) in state.displays.groupBy { it.world }) {
        val texts = items.count { it.text }
        val other = state.dynamicRules.worldTextTableFor(id).effectiveEntries(root.mapForWorld(id)).size
        require((texts == 0 || texts + other <= TextDisplayLimits.MAX_WORLD_TEXTS_PER_SUBWORLD) &&
            items.size - texts <= MarkerDisplayState.LIMIT)
    }
}
