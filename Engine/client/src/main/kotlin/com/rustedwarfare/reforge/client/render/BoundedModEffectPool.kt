package com.rustedwarfare.reforge.client.render

import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.badlogic.gdx.math.MathUtils

/** Intrusive queue preserves age order even when short-lived particles leave holes. */
internal class BoundedModEffectPool(private val store: BattlefieldAtlasStore) {
    private class Particle {
        var next = -1
        var serial = 0L
        lateinit var style: VisualEffect
        var frames: Array<TextureRegion>? = null
        var follow: String? = null
        var x = 0f
        var y = 0f
        var heading = 0f
        var dx = 0f
        var dy = 0f
        var born = 0f
        var rotation = 0f
    }
    private val slots = Array(2048) { i -> Particle().also { it.next = if (i == 2047) -1 else i+1 } }
    private var free = 0
    private var head = -1
    private var tail = -1
    private var seed = 47
    var count = 0
        private set
    var emitted = 0L
        private set
    val oldest: Long get() = if (head < 0) -1L else slots[head].serial
    private var budget = 0

    fun clear() {
        while (head >= 0) {
            val next = slots[head].next
            slots[head].next = free
            free = head
            head = next
        }
        tail = -1
        count = 0
        seed = 47
    }

    fun burst(rig: UnitVisuals, names: List<String>, time: Float, x: Float, y: Float, dir: Float, follow: String?) {
        budget = 64
        cascade(rig,names,time,x,y,dir,follow,0)
    }

    private fun cascade(rig: UnitVisuals, names: List<String>, time: Float, x: Float, y: Float, dir: Float,
                        follow: String?, depth: Int) {
        if (depth >= 6) return
        for (i in names.indices) {
            if (budget-- <= 0) return
            val fx = rig.effects[names[i]] ?: continue
            spawn(fx,time,x,y,dir,follow)
            if (fx.emit.isNotEmpty()) cascade(rig,fx.emit,time,x,y,dir,follow,depth+1)
        }
    }

    fun spawn(fx: VisualEffect, time: Float, x: Float, y: Float, dir: Float, follow: String?) {
        val index: Int
        if (free >= 0) {
            index = free
            free = slots[index].next
            count++
        } else {
            index = head
            head = slots[head].next
        }
        if (tail >= 0) slots[tail].next = index else head = index
        tail = index
        val slot = slots[index]
        slot.next = -1
        slot.serial = ++emitted
        slot.style = fx
        slot.frames = fx.image?.let { store.strips[it] }
        slot.follow = if (fx.attached) follow else null
        slot.born = time
        val cos = MathUtils.cosDeg(dir-90f)
        val sin = MathUtils.sinDeg(dir-90f)
        slot.heading = dir
        slot.x = x
        slot.y = y
        slot.dx = fx.vy * cos - fx.vx * sin
        slot.dy = fx.vy * sin + fx.vx * cos - fx.rise
        seed = seed * 1664525 + 1013904223
        slot.rotation = -dir - fx.dir + if (fx.image == null) (seed ushr 24) * 1.4f else 0f
    }

    fun draw(batch: SpriteBatch, map: MapProjection, time: Float, units: Map<String,UnitObservation>, under: Boolean) {
        var index = head
        var previous = -1
        while (index >= 0) {
            val p = slots[index]
            val next = p.next
            val fx = p.style
            val age = time - p.born
            if (age < 0f || age >= fx.life) {
                if (previous >= 0) slots[previous].next = next else head = next
                if (tail == index) tail = previous
                p.next = free
                free = index
                count--
            } else {
                previous = index
                if (under == fx.under) {
                    val anchor = p.follow?.let { units[it] }
                    if (anchor != null) {
                        p.x = anchor.position.x.toFloat()
                        p.y = (anchor.position.y - anchor.height).toFloat()
                    }
                    val angle = p.heading - 90f
                    val x = map.x((p.x + p.dx*age + fx.y*MathUtils.cosDeg(angle) - fx.x*MathUtils.sinDeg(angle)).toDouble())
                    val y = map.y((p.y + p.dy*age + fx.y*MathUtils.sinDeg(angle) + fx.x*MathUtils.cosDeg(angle)).toDouble())
                    val t = age / fx.life
                    val frames = p.frames
                    val image = if (frames != null) frames[(t * frames.size).toInt().coerceAtMost(frames.lastIndex)]
                        else store.spark
                    val size = (fx.start + (fx.end - fx.start) * t) * map.scale.toFloat()
                    val w = image.regionWidth * size
                    val h = image.regionHeight * size
                    val alpha = fx.alpha * (if (age < fx.fadeIn) age / fx.fadeIn else 1f) * (if (fx.fadeOut) 1f-t else 1f)
                    val rgb = fx.rgb
                    batch.setColor((rgb ushr 16) / 255f,(rgb ushr 8 and 255) / 255f,(rgb and 255) / 255f,alpha)
                    batch.draw(image,x-w/2,y-h/2,w/2,h/2,w,h,1f,1f,p.rotation)
                }
            }
            index = next
        }
    }
}
