package com.rustedwarfare.reforge.client.render

import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.badlogic.gdx.math.MathUtils
import com.rustedwarfare.reforge.client.session.MatchPlayerColors
import com.rustedwarfare.reforge.client.session.SandboxFrame
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.client.overlay.UnitOverheadStackLayout
import kotlin.math.roundToInt

private fun VisualClip.onFire() = "attack" in states || "shoot" in states || "fire" in states

internal fun previewClip(clips: List<VisualClip>, pose: String) = clips.firstOrNull {
    when (pose) {
        "attack" -> it.onFire()
        "move" -> "move" in it.states || "moving" in it.states
        else -> pose in it.states
    }
} ?: clips.firstOrNull { "idle" in it.states }

internal fun animationPulse(unitId: String, events: List<com.rustedwarfare.reforge.core.sim.Event>,
                            clips: List<VisualClip>, bindings: Map<String,String>): VisualClip? {
    var requested: VisualClip? = null
    var fired = false
    for (i in events.indices) {
        val event = events[i]
        if (event.unitId != unitId) continue
        if (event.kind == "projectile-fired") fired = true
        if (!event.kind.startsWith("mod-action:")) continue
        val name = bindings[event.kind]
        val match = if (name != null) clips.firstOrNull { it.name == name }
            else clips.firstOrNull { event.kind.substringAfter(':').lowercase() in it.states }
        if (match != null) requested = match
    }
    return requested ?: if (fired) clips.firstOrNull {
        it.onFire()
    } else null
}

internal class UnitDecalBatchRenderer(private val store: BattlefieldAtlasStore, private val map: MapProjection,
                                     resources: SandboxRenderResources) {
    private class Weapon(name: String, val rig: UnitVisuals, projectile: String) {
        val fire = rig.hooks["fire:$name"]
        val born = rig.hooks["effectOnCreate:$projectile"]
        val hit = rig.hooks["explodeEffect:$projectile"]
        val trail = rig.hooks["trailEffect:$projectile"]
    }
    private class Rig(val data: UnitVisuals) {
        val weapons = data.projectiles.mapValues { (name,projectile) -> Weapon(name,data,projectile) }
        val actions = data.actions.mapKeys { "mod-action:" + it.key }
        val limbs = data.limbs.associateBy { it.id }
    }
    private val rigs = resources.units.filterValues { it.visuals != null }.mapValues { Rig(it.value.visuals!!) }
    private val players = mutableMapOf<String,KeyframeAnimationPlayer>()
    private val flying = mutableMapOf<String,Weapon>()
    val pool = BoundedModEffectPool(store)
    var enabled = true
    private var step = Long.MIN_VALUE
    private var time = 0f

    // Preserve the standard material codes. Remaining finite odd bytes encode team opacity.
    fun shader(): ShaderProgram {
        val vertex = MatchPlayerColors.VERTEX_SHADER.replace("if (team > 0.5) {",
            "if (team > 0.5 && code >= 25.0) { v_color = vec4(1.0,1.0,1.0,(code-25.0)/100.0); } else if (team > 0.5) {")
        val shader = ShaderProgram(vertex,MatchPlayerColors.FRAGMENT_SHADER)
        check(shader.isCompiled) { shader.log }
        return shader
    }

    private fun sample(unit: UnitObservation, rig: Rig, frame: SandboxFrame) {
        if (rig.data.animations.isEmpty()) return
        val player = players.getOrPut(unit.unitId) { KeyframeAnimationPlayer() }
        player.observed = step
        if (player.sampled == step) return
        player.sampled = step
        val pulse = animationPulse(unit.unitId,frame.observation.events,rig.data.animations,rig.actions)
        val clips = rig.data.animations
        if (enabled && player.until >= 0f && time >= player.until) player.emit(rig.data,pool,unit,time)
        if (pulse != null) player.select(pulse,time,true)
        else if (time >= player.until) {
            val moving = kotlin.math.abs(unit.speed) > 0.001 || unit.moveTarget != null
            player.select(clips.firstOrNull { if (moving) "move" in it.states || "moving" in it.states
                else "idle" in it.states },time)
        }
        if (enabled) player.emit(rig.data,pool,unit,time)
    }

    fun preview(unit: UnitObservation, pose: String, ticks: Float) {
        time = ticks
        val clips = rigs[unit.typeId]?.data?.animations ?: return
        val clip = previewClip(clips,pose)
        players.getOrPut(unit.unitId) { KeyframeAnimationPlayer() }.select(clip, time)
    }

    fun reset() {
        players.clear()
        flying.clear()
        pool.clear()
        step = Long.MIN_VALUE
    }

    fun begin(frame: SandboxFrame) {
        val obs = frame.observation
        time = obs.simulationTime.toFloat()
        if (step == obs.stepIndex) return
        if (obs.stepIndex < step) reset()
        step = obs.stepIndex
        for (i in obs.units.indices) {
            val unit = obs.units[i]
            sample(unit,rigs[unit.typeId] ?: continue,frame)
        }
        if (step % 120L == 0L) players.entries.removeAll { it.value.observed != step }
        if (!enabled) return
        val units = frame.unitsById
        for (i in obs.events.indices) {
            val event = obs.events[i]
            val unit = units[event.unitId] ?: continue
            val rig = rigs[unit.typeId]?.data ?: continue
            val names = rig.hooks[if (event.kind == "unit-died") "death" else event.kind] ?: continue
            pool.burst(rig,names,time,unit.position.x.toFloat(),(unit.position.y-unit.height).toFloat(),
                unit.heading.toFloat(),unit.unitId)
        }
        for (i in obs.projectileEvents.indices) {
            val event = obs.projectileEvents[i]
            val rig = units[event.sourceUnitId]?.let { rigs[it.typeId] }
            val weapon = rig?.weapons?.get(event.sourceWeaponName) ?: rig?.weapons?.values?.singleOrNull()
                ?: flying[event.token] ?: continue
            val x = event.position.x.toFloat()
            val y = (event.position.y-event.height).toFloat()
            val dir = event.heading.toFloat()
            if (event.kind == "born" || event.kind == "rearmed") {
                if (weapon.trail != null || weapon.hit != null) flying[event.token] = weapon
                weapon.fire?.let { pool.burst(weapon.rig,it,time,x,y,dir,event.sourceUnitId) }
                weapon.born?.let { pool.burst(weapon.rig,it,time,x,y,dir,event.sourceUnitId) }
            } else if (event.kind == "impact") {
                val changed = event.appearance.name.takeIf { it.startsWith("effect:") }
                if (changed != null) {
                    val name = changed.removePrefix("effect:").removePrefix("CUSTOM:").removePrefix("CUSTOM|")
                    weapon.rig.effects[name]?.let { pool.spawn(it,time,x,y,dir,event.targetUnitId) }
                } else weapon.hit?.let { pool.burst(weapon.rig,it,time,x,y,dir,event.targetUnitId) }
            }
        }
        for (i in obs.projectiles.indices) {
            val shot = obs.projectiles[i]
            val weapon = flying[shot.token] ?: continue
            weapon.trail?.let { pool.burst(weapon.rig,it,time,shot.position.x.toFloat(),
                (shot.position.y-shot.height).toFloat(),shot.heading.toFloat(),null) }
        }
        if (flying.size > obs.projectiles.size + 128)
            flying.keys.retainAll(obs.projectiles.mapTo(hashSetOf()) { it.token })
    }

    fun particles(batch: SpriteBatch, frame: SandboxFrame, under: Boolean) {
        if (enabled && pool.count != 0) pool.draw(batch,map,time,frame.unitsById,under)
    }

    private class Pose {
        var x = 0f
        var y = 0f
        var dir = 0f
        var scale = 1f
        var opacity = 1f
        var frame = 0
        fun set(px: Float, py: Float, angle: Float, size: Float, alpha: Float, index: Int = 0) {
            x = px; y = py; dir = angle; scale = size; opacity = alpha; frame = index
        }
        fun offset(base: Pose, dx: Float, dy: Float) {
            val cos = MathUtils.cosDeg(base.dir)
            val sin = MathUtils.sinDeg(base.dir)
            x = base.x + (dx*cos - dy*sin)*base.scale
            y = base.y + (dx*sin + dy*cos)*base.scale
        }
    }
    private val body = Pose()
    private val part = Pose()
    private val layer = Pose()
    private var player: KeyframeAnimationPlayer? = null
    private var owner = 0
    private var lockLegs = false
    private fun channel(id: String, key: String, default: Float = 0f) = player?.value(id,key,time) ?: default
    private fun Pose.animate(id: String, base: Pose, dx: Float = 0f, dy: Float = 0f) {
        offset(base,dx+channel(id,"x"),dy+channel(id,"y"))
        dir += channel(id,"dir")
        scale *= channel(id,"scale",1f)
        opacity *= channel(id,"alpha",1f)
        frame = channel(id,"frame").roundToInt()
    }
    private fun draw(batch: SpriteBatch, pose: Pose, region: TextureRegion, team: Boolean, width: Float = 0f,
                     height: Float = 0f, angle: Float = pose.dir, stack: UnitOverheadStackLayout? = null, unitId: String = "") {
        if (pose.opacity <= 0f || pose.scale <= 0f) return
        val a = pose.opacity.coerceAtMost(1f)
        if (team) {
            val code = if (a == 1f) 1 else 25 + (a*50f).roundToInt()*2
            batch.packedColor = Float.fromBits((Integer.reverseBytes(owner) ushr 8) or (code shl 24))
        } else batch.setColor(1f,1f,1f,a)
        val w = if (width != 0f) width else region.regionWidth * pose.scale
        val h = if (height != 0f) height else region.regionHeight * pose.scale
        stack?.recordSprite(unitId, pose.y, w, h, angle)
        batch.draw(region,pose.x-w/2,pose.y-h/2,w/2,h/2,w,h,1f,1f,angle)
    }
    private fun image(strip: SpriteStrip, frame: Int) = store.strips.getValue(strip)[frame % strip.frames]
    private fun limb(limb: VisualLimb) {
        part.set(body.x,body.y,body.dir+limb.dir,body.scale*limb.scale,body.opacity*limb.alpha)
        if (lockLegs && limb.id.startsWith("leg")) part.offset(body,limb.x,limb.y)
        else part.animate(limb.id,body,limb.x,limb.y)
        part.y += channel(limb.id,"height") * map.scale.toFloat()
    }
    private fun limbs(batch: SpriteBatch, rig: Rig, under: Boolean) {
        for (i in rig.data.limbs.indices) {
            val limb = rig.data.limbs[i]
            if (limb.under != under) continue
            limb(limb)
            limb.joint?.let {
                layer.offset(body,limb.mountX,limb.mountY)
                val dx = part.x-layer.x
                val dy = part.y-layer.y
                layer.set(layer.x+dx/2,layer.y+dy/2,MathUtils.atan2Deg(dy,dx)-90f,part.scale,part.opacity)
                draw(batch,layer,image(it,part.frame),limb.teamColors,height = kotlin.math.hypot(dx,dy))
            }
            limb.image?.let { draw(batch,part,image(it,part.frame),limb.teamColors) }
        }
    }
    private fun turret(p: UnitSceneProjector.ProjectedUnit, index: Int, id: String) {
        val t = p.turrets[index]
        part.set(t.x+body.x-p.bodyX,t.y+body.y-p.bodyY,t.rotation,1f,body.opacity)
        layer.set(part.x,part.y,body.dir,body.scale,body.opacity)
        part.animate(id,layer)
    }
    private fun decals(batch: SpriteBatch, p: UnitSceneProjector.ProjectedUnit, rig: Rig, z: DecalLayer) {
        val decals = rig.data.decals
        for (i in decals.indices) {
            val decal = decals[i]
            if (decal.layer != z || p.unit.visibleDecals and (1L shl i) == 0L) continue
            val anchor = when {
                decal.anchor == "body" -> body
                decal.anchor.startsWith("turret") -> {
                    val j = p.turrets.indexOfFirst { it.weaponName == decal.anchor.removePrefix("turret") }
                    if (j < 0 && p.turrets.size != 1) continue
                    turret(p,j.coerceAtLeast(0),decal.anchor)
                    part.scale *= body.scale
                    part
                }
                else -> { limb(rig.limbs.getValue(decal.anchor)); part }
            }
            val sample = p.unit.visualOverrides?.decals?.get(i)
            val sx = sample?.scaleX ?: decal.scaleX
            val sy = sample?.scaleY ?: decal.scaleY
            val scale = sample?.scale ?: decal.scale
            layer.set(anchor.x,anchor.y,anchor.dir+decal.dir,anchor.scale*kotlin.math.abs(scale),
                anchor.opacity*(sample?.alpha ?: decal.alpha))
            layer.offset(anchor,sample?.x ?: decal.x,sample?.y ?: decal.y)
            layer.x += (sample?.dx ?: decal.dx) * map.scale.toFloat()
            layer.y -= (sample?.dy ?: decal.dy) * map.scale.toFloat()
            for (k in decal.images.indices) {
                val cell = image(decal.images[k],sample?.frame ?: decal.frame ?: anchor.frame)
                if (sx != 0f && sy != 0f) draw(batch,layer,cell,decal.teamColors,
                    cell.regionWidth*anchor.scale*scale*sx,cell.regionHeight*anchor.scale*scale*sy)
            }
        }
    }

    private fun bodyImage(p: UnitSceneProjector.ProjectedUnit): TextureRegion {
        val frames = store.bodies.getValue(p.unit.typeId)
        val sheet = p.definition.visuals?.sheet
        if (sheet == null || sheet.rows*sheet.columns != frames.size) return frames[body.frame % frames.size]
        return frames[sheet.cell(body.frame, if (sheet.turret) p.unit.turretHeading else p.unit.heading)]
    }

    private fun bodyAngle(p: UnitSceneProjector.ProjectedUnit) =
        if (p.definition.visuals?.sheet?.rotate == false) 0f else body.dir

    // Reuse the same atlas cell, transform and alpha as the animated body.
    fun drawShadow(batch: SpriteBatch, p: UnitSceneProjector.ProjectedUnit) {
        val position = p.shadows.firstOrNull() ?: return
        player = players[p.unit.unitId]
        body.set(position.x, position.y, position.rotation, (p.definition.imageScale * map.scale).toFloat(), p.unitAlpha)
        body.animate("body", body)
        val cell = bodyImage(p)
        val w = cell.regionWidth * body.scale
        val h = cell.regionHeight * body.scale
        batch.setColor(0f, 0f, 0f, .45f * body.opacity)
        batch.draw(cell, body.x-w/2, body.y-h/2, w/2, h/2, w, h, 1f, 1f, bodyAngle(p))
    }

    fun drawUnit(batch: SpriteBatch, p: UnitSceneProjector.ProjectedUnit, stack: UnitOverheadStackLayout?): Boolean {
        val rig = rigs[p.unit.typeId] ?: return false
        if (rig.data.sheet == null && rig.data.limbs.isEmpty() && rig.data.animations.isEmpty() && rig.data.decals.isEmpty()) return false
        val key = p.unit.typeId
        player = players[p.unit.unitId]
        owner = p.ownerRgb
        lockLegs = p.unit.attachment?.lockLegs == true
        body.set(p.bodyX,p.bodyY,p.bodyRotation,(p.definition.imageScale*map.scale).toFloat(),p.unitAlpha)
        body.animate("body",body)
        decals(batch,p,rig,DecalLayer.SHADOW)
        if (p.unit.alive) limbs(batch,rig,true)
        decals(batch,p,rig,DecalLayer.BEFORE_BODY)
        if (p.unit.alive) {
            draw(batch, body, bodyImage(p), true, angle = bodyAngle(p), stack = stack, unitId = p.unit.unitId)
            limbs(batch,rig,false)
        } else store.corpses[key]?.let { draw(batch,body,it,false) }
        decals(batch,p,rig,DecalLayer.AFTER_BODY)
        if (p.unit.alive) for (i in p.turrets.indices) {
            val t = p.turrets[i]
            val name = t.weaponName
            val region = if (name == null) store.turrets[key] else store.namedTurrets[key to name]
            if (region == null) continue
            turret(p,i,"turret" + (name ?: rig.weapons.keys.firstOrNull() ?: "1"))
            val size = t.drawSize(region.regionWidth,region.regionHeight)
            draw(batch, part, region, true, (size.width*map.scale*part.scale).toFloat(),
                (size.height*map.scale*part.scale).toFloat(), stack = stack, unitId = p.unit.unitId)
        }
        decals(batch,p,rig,DecalLayer.BEFORE_UI)
        decals(batch,p,rig,DecalLayer.ON_TOP)
        return true
    }
}
