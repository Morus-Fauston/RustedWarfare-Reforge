package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.DecalSample
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitVisualObservation

// Send only sampled visual values across the observation boundary, never unit memory.
internal fun visualSample(state: StepState, input: Scenario, unit: MutableUnit, name: String?): UnitVisualObservation? {
    val layers = unit.definition.visuals?.decals.orEmpty()
    // A retired, non-selectable native helper without wreck art stays in the death ledger only.
    val def = unit.definition
    if (!unit.alive && def.nativeIni && def.movement.unselectable && def.durability?.deadImagePath == null &&
        def.combat?.deadImagePath == null) return name?.let { UnitVisualObservation(it, 0L) }
    if (layers.isEmpty()) return name?.let { UnitVisualObservation(it, 0L) }
    var mask = 0L
    var samples: MutableMap<Int, DecalSample>? = null
    for ((index, layer) in layers.withIndex()) {
        if (layer.aliveOnly && !unit.alive) continue
        try {
            if (layer.condition?.test(state, input, unit) == false) continue
            if (layer.expressions.isNotEmpty()) {
                val evaluator = LogicBooleanEvaluator(state, input, unit)
                fun value(key: String, default: Float): Float {
                    val node = layer.expressions[key] ?: return default
                    val number = evaluator.evaluate(node) as Double
                    require(number.isFinite())
                    return number.coerceIn(-1e6, 1e6).toFloat()
                }
                fun offset(key: String) = if (key in layer.expressions) value(key,0f) else null
                val sample = DecalSample(value("imageScale",layer.scale), value("imageScaleX",layer.scaleX),
                    value("imageScaleY",layer.scaleY), value("alpha",layer.alpha).coerceIn(0f,1f),
                    if ("frame" in layer.expressions) value("frame",0f).toInt().coerceAtLeast(0) else null,
                    offset("xOffsetRelative"),offset("yOffsetRelative"),offset("xOffsetAbsolute"),offset("yOffsetAbsolute"))
                if (samples == null) samples = mutableMapOf()
                samples[index] = sample
            }
            mask = mask or (1L shl index)
        } catch (_: IllegalArgumentException) {
            // An undefined runtime value hides only this decorative layer for this sample.
        }
    }
    return UnitVisualObservation(name, mask, samples.orEmpty())
}
