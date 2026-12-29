package com.rustedwarfare.reforge.core.content

import java.nio.file.Path

data class SpriteStrip(val path: Path, val frames: Int, val columns: Int = frames)
data class VisualLimb(val id: String, val image: SpriteStrip?, val joint: SpriteStrip?, val x: Float, val y: Float,
    val mountX: Float, val mountY: Float, val dir: Float, val scale: Float, val alpha: Float,
    val under: Boolean, val teamColors: Boolean)
data class KeyPoint(val time: Float, val value: Float)
data class AnimationTrack(val part: String, val channel: String, val keys: List<KeyPoint>)
data class EffectCue(val time: Float, val names: List<String>, val x: Float, val y: Float)
data class VisualClip(val name: String, val states: Set<String>, val tracks: List<AnimationTrack>,
    val duration: Float, val pingPong: Boolean, val blendIn: Float, val blendOut: Float,
    val cues: List<EffectCue> = emptyList())

enum class DecalLayer { SHADOW, BEFORE_BODY, AFTER_BODY, BEFORE_UI, ON_TOP }
class VisualDecal internal constructor(val images: List<SpriteStrip>, val layer: DecalLayer, val order: Float,
    internal val condition: LogicNode?, val aliveOnly: Boolean, val nonPreview: Boolean, val anchor: String,
    val x: Float, val y: Float, val dx: Float, val dy: Float, val dir: Float, val scale: Float, val alpha: Float,
    val teamColors: Boolean, val frame: Int?, val scaleX: Float = 1f, val scaleY: Float = 1f,
    internal val expressions: Map<String, LogicNode> = emptyMap())

data class EffectFrames(val strip: String?, val start: Int, val end: Int, val rate: Float,
    val pingPong: Boolean, val loop: Boolean, val jitter: Map<String,Float>) {
    fun frame(age: Float, initial: Int = start, speed: Float = rate): Int {
        val span = end - initial
        if (span <= 0) return initial
        val limit = if (pingPong) span * 2 else span
        val offset = (age * speed).toInt().coerceAtLeast(0)
        val index = if (loop) offset % (if (pingPong) limit else limit + 1) else minOf(offset,limit)
        return initial + if (index > span) limit - index else index
    }
}

data class VisualEffect(val image: SpriteStrip? = null, val life: Float = 30f, val start: Float = 1f,
    val end: Float = 2f, val alpha: Float = 1f, val rgb: Int = 0xffcb72, val fadeIn: Float = 0f,
    val fadeOut: Boolean = true, val x: Float = 0f, val y: Float = 0f, val vx: Float = 0f, val vy: Float = 0f,
    val rise: Float = 0f, val dir: Float = 0f, val attached: Boolean = false, val under: Boolean = false,
    val emit: List<String> = emptyList(), val sequence: EffectFrames? = null)

class UnitVisuals internal constructor(val limbs: List<VisualLimb>, val animations: List<VisualClip>,
    val decals: List<VisualDecal>, val effects: Map<String, VisualEffect>, val actions: Map<String, String>,
    val hooks: Map<String, List<String>>, val projectiles: Map<String, String>,
    val actionIcons: Map<String, java.nio.file.Path> = emptyMap(), val autoShadow: Boolean = false,
    val sheet: BodySheet? = null)

/** Frame offsets are measured in whole cells, independently of world rotation. */
data class BodySheet internal constructor(val columns: Int, val rows: Int, val rotate: Boolean,
    val turret: Boolean, val interval: Float, val start: Float, val strideX: Int, val strideY: Int) {
    fun cell(frame: Int, heading: Double): Int {
        val base = frame.coerceIn(0, columns*rows - 1)
        if (interval == 0f) return base
        val step = kotlin.math.abs(interval)
        val angle = if (interval < 0f) -heading.toFloat() else heading.toFloat()
        val offset = (angle - start).mod(360f)
        val index = ((offset + step*.5f) / step).toInt().mod((360f / step).toInt())
        val x = base % columns + strideX*index
        val y = base / columns + strideY*index
        return if (x < columns && y < rows) y*columns + x else base
    }
}
