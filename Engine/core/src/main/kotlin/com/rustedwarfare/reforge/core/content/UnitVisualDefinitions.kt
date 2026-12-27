package com.rustedwarfare.reforge.core.content

import java.nio.file.Path

data class SpriteStrip(val path: Path, val frames: Int)
data class VisualLimb(val id: String, val image: SpriteStrip, val joint: SpriteStrip?, val x: Float, val y: Float,
    val mountX: Float, val mountY: Float, val dir: Float, val scale: Float, val alpha: Float,
    val under: Boolean, val teamColors: Boolean)
data class KeyPoint(val time: Float, val value: Float)
data class AnimationTrack(val part: String, val channel: String, val keys: List<KeyPoint>)
data class VisualClip(val name: String, val states: Set<String>, val tracks: List<AnimationTrack>,
    val duration: Float, val pingPong: Boolean, val blendIn: Float, val blendOut: Float)

enum class DecalLayer { SHADOW, BEFORE_BODY, AFTER_BODY, BEFORE_UI, ON_TOP }
class VisualDecal internal constructor(val images: List<SpriteStrip>, val layer: DecalLayer, val order: Float,
    internal val condition: LogicNode?, val aliveOnly: Boolean, val nonPreview: Boolean, val anchor: String,
    val x: Float, val y: Float, val dx: Float, val dy: Float, val dir: Float, val scale: Float, val alpha: Float,
    val teamColors: Boolean, val frame: Int?)

data class VisualEffect(val image: SpriteStrip? = null, val life: Float = 30f, val start: Float = 1f,
    val end: Float = 2f, val alpha: Float = 1f, val rgb: Int = 0xffcb72, val fadeIn: Float = 0f,
    val fadeOut: Boolean = true, val x: Float = 0f, val y: Float = 0f, val vx: Float = 0f, val vy: Float = 0f,
    val rise: Float = 0f, val dir: Float = 0f, val attached: Boolean = false, val under: Boolean = false,
    val emit: List<String> = emptyList())

class UnitVisuals internal constructor(val limbs: List<VisualLimb>, val animations: List<VisualClip>,
    val decals: List<VisualDecal>, val effects: Map<String, VisualEffect>, val actions: Map<String, String>,
    val hooks: Map<String, List<String>>, val projectiles: Map<String, String>)
