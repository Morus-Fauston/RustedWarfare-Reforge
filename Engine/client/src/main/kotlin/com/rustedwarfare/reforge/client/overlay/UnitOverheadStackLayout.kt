package com.rustedwarfare.reforge.client.overlay

import com.badlogic.gdx.math.Rectangle
import kotlin.math.abs

internal class UnitOverheadStackLayout {
    // Track only targets with an overhead layer. The unmarked battlefield keeps the radius-only fast path.
    val spriteTops = hashMapOf<String, Float>()
    fun track(id: String) { spriteTops[id] = Float.NEGATIVE_INFINITY }
    fun beginOverheads(view: com.rustedwarfare.reforge.core.sim.PlayerObservation) {
        spriteTops.clear()
        if (view.markers.isEmpty() && view.unitTexts.isEmpty() && view.buttons.isEmpty()) return
        for (cue in view.markers) cue.unitId?.let(::track)
        for (cue in view.unitTexts) cue.unitId?.let(::track)
        for (cue in view.buttons) cue.unitId?.let(::track)
    }

    fun recordSprite(id: String, center: Float, w: Float, h: Float, rotation: Float) {
        val top = spriteTops[id] ?: return
        val radians = rotation.toDouble() * kotlin.math.PI / 180.0
        val extent = (abs(kotlin.math.sin(radians)) * w + abs(kotlin.math.cos(radians)) * h).toFloat() / 2
        spriteTops[id] = maxOf(top, center + extent)
    }

    fun barBase(id: String, top: Float) = maxOf(top, spriteTops[id] ?: top) + 3.5f

    fun bars(id: String, x: Float, top: Float, width: Float, shield: Boolean): Rectangle {
        val bottom = barBase(id, top)
        return Rectangle(x - width / 2, bottom - 1, width, if (shield) 10f else 6f)
    }

    fun next(rect: Rectangle): Float = rect.y + rect.height + 6f
}
