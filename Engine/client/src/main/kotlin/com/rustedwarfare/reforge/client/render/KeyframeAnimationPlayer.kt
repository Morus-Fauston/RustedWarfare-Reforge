package com.rustedwarfare.reforge.client.render

import com.rustedwarfare.reforge.core.content.*
import kotlin.math.max

/** Time in simulation ticks. Freeze the outgoing pose at transition time. */
internal class KeyframeAnimationPlayer {
    private var selected: VisualClip? = null
    private var start = 0f
    private var blend = 0f
    private val outgoing = mutableMapOf<String,MutableMap<String,Float>>()
    var until = -1f
    var sampled = -1L
    var observed = -1L

    fun select(next: VisualClip?, now: Float, restart: Boolean = false) {
        if (!restart && next === selected) return
        val previous = selected
        if (previous != null || outgoing.isNotEmpty()) {
            previous?.tracks?.forEach {
                outgoing.getOrPut(it.part) { mutableMapOf() }.putIfAbsent(it.channel,default(it.channel))
            }
            for ((part,values) in outgoing) for (point in values.entries)
                point.setValue(value(part,point.key,now))
        }
        blend = max(previous?.blendOut ?: 0f,next?.blendIn ?: 0f)
        start = now
        selected = next
        if (restart && next != null) until = now + next.duration * (if (next.pingPong) 2 else 1)
    }

    private fun default(channel: String) = if (channel == "scale" || channel == "alpha") 1f else 0f

    fun value(part: String, channel: String, now: Float): Float {
        val clip = selected
        val elapsed = (now-start).coerceAtLeast(0f)
        var target = default(channel)
        if (clip != null) {
            val t = elapsed % (if (clip.pingPong) clip.duration * 2 else clip.duration)
            val index = clip.tracks.indexOfFirst { it.part == part && it.channel == channel }
            if (index >= 0) {
                val track = clip.tracks[index]
                val time = if (t > clip.duration) 2 * clip.duration - t else t
                var from = 0f
                for (k in track.keys.indices) {
                    val point = track.keys[k]
                    if (time < point.time) {
                        target += (point.value-target) * ((time-from)/(point.time-from))
                        break
                    }
                    target = point.value
                    from = point.time
                }
            }
        }
        if (elapsed >= blend) return target
        val old = outgoing[part]?.get(channel) ?: default(channel)
        return old + (target-old) * (elapsed/blend)
    }
}
