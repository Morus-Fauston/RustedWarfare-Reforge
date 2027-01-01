package com.rustedwarfare.reforge.client.render

import com.badlogic.gdx.math.Matrix4
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.graphics.glutils.ShaderProgram
import com.badlogic.gdx.math.MathUtils
import com.badlogic.gdx.math.Rectangle
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.MatchPlayerColors
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.math.*

internal enum class PreviewPose(val state: String) { IDLE("idle"), MOVE("move"), ATTACK("attack") }

/** Single selected atlas, small independent thumbnail LRU. Neither owns match resources. */
internal class UnitEncyclopediaPreviewRenderer(
    private val content: LoadedContentSet,
    visuals: PreparedVisualAssets?,
) : AutoCloseable {
    private val scene = Scenario("preview",
        MapDefinition(32,32,20,20,emptyList(),IntArray(1024),BlockingGrid(32,32,BooleanArray(1024))),
        content.units, listOf(Player("local",PlayerControl.LOCAL,"a"),Player("other",PlayerControl.NONE,"b")), emptyList(),
        CoordinateModel("p001.coordinate.v1","2d","x-right","y-down","top-left","world-unit","double","ieee754-binary64"),
        TimeModel("p001.time.v1","sim-tick","ieee754-binary64","fixed-explicit-delta"),MovementContract(16.0,4.0))
    private val resources = SandboxRenderResources.from(scene).let { base ->
        base.withUnits(base.units.mapValues { (id, image) ->
            val art = visuals?.units?.get(id)?.takeIf {
                content.provenance[id]?.packageId == DefaultBaseContentPack.ID
            }
            val replacement = art?.bindings()
            val mapped = if (replacement != null && image.imageBindings().images.keys.all { it in replacement.images })
                image.withImages(replacement) else image
            mapped.copy(preload = true)
        })
    }
    private val projection = MapProjection(600.0,400.0)
    private var atlas = BattlefieldAtlasStore()
    private var decals: UnitDecalBatchRenderer? = null
    private var shader: ShaderProgram? = null
    private var selected: String? = null
    private var sample: UnitVisualObservation? = null
    private data class Icon(val file: Path, val columns: Int, val rows: Int)
    private val icons = LinkedHashMap<Icon, Texture?>(64, .75f, true)
    private var uploads = 0
    private val saved = Matrix4()
    private val transformed = Matrix4()
    val thumbnailCount get() = icons.size
    val resident get() = atlas.units.keys.toSet()
    val visibleLayers get() = sample?.visibleDecals

    fun beginFrame() { uploads = 0 }

    fun thumbnail(batch: SpriteBatch, id: String, x: Float, y: Float, size: Float) {
        val a = resources.units.getValue(id)
        val key = Icon(a.imagePath, a.totalFrames, a.visuals?.sheet?.rows ?: 1)
        if (key !in icons && uploads < 2) {
            uploads++
            batch.flush()
            if (icons.size >= 64) icons.remove(icons.keys.first())?.dispose()
            icons[key] = runCatching { makeThumbnail(key) }.getOrNull()
        }
        val tex = icons[key] ?: return
        batch.packedColor = com.badlogic.gdx.graphics.Color.WHITE_FLOAT_BITS // Untinted sprite, independent of panel ink.
        batch.draw(tex,x,y,size,size)
    }

    private fun makeThumbnail(key: Icon): Texture {
        val source = SpriteDecoder().load(key.file,key.columns)
        try {
            val w = source.width / key.columns
            val h = source.height / key.rows
            val scale = 56f / max(w,h)
            val small = Pixmap(56,56,Pixmap.Format.RGBA8888)
            try {
                val dw = max(1,(w*scale).roundToInt())
                val dh = max(1,(h*scale).roundToInt())
                small.blending = Pixmap.Blending.None
                small.drawPixmap(source,0,0,w,h,(56-dw)/2,(56-dh)/2,dw,dh)
                return Texture(small).apply { setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear) }
            } finally { small.dispose() }
        } finally { source.dispose() }
    }

    // Obtain the engine's evaluated conditions and numeric overrides at initial health.
    // No time step, command, network host, lobby or player save participates.
    private fun initialLayers(id: String): UnitVisualObservation? {
        val layers = content.units.getValue(id).visuals?.decals.orEmpty()
        if (layers.isEmpty()) return null
        val setup = scene.copy(unitDefinitions = mapOf(id to content.units.getValue(id)), units = listOf(UnitSpawn("display","local",id,Position(320.0,320.0),0.0)),
            combatContract = CombatContract(1,-1,mapOf("display" to 1L),2L),
            economyContract = EconomyContract(mapOf("local" to 0L,"other" to 0L)))
        val initial = (SimulationContext.initialize(setup) as? InitResult.Accepted)?.context
            ?.observe()?.units?.firstOrNull { it.unitId == "display" }?.visualOverrides
        var mask = initial?.visibleDecals ?: 0L
        for (i in layers.indices) if (layers[i].nonPreview) mask = mask and (1L shl i).inv()
        return UnitVisualObservation(null, mask, initial?.decals.orEmpty())
    }

    private fun select(id: String, batch: SpriteBatch) {
        if (selected == id) return
        batch.flush()
        clearSelection()
        selected = id
        val group = resources.withUnits(mapOf(id to resources.units.getValue(id)))
        try {
            BattlefieldAtlasLoader.loadPreview(group,projection,atlas)
            val renderer = UnitDecalBatchRenderer(atlas,projection,group)
            if (shader == null) shader = renderer.shader()
            sample = try {
                initialLayers(id)
            } catch (failure: Exception) {
                com.badlogic.gdx.Gdx.app.error("preview", "Could not evaluate decal overrides", failure)
                null
            }
            decals = renderer
        } catch (error: Exception) {
            clearSelection()
            selected = id // Retry only on a fresh selection or a new asset generation.
            com.badlogic.gdx.Gdx.app.error("preview", "Could not prepare unit preview", error)
        }
    }

    fun draw(batch: SpriteBatch, id: String, area: Rectangle, pose: PreviewPose, seat: Int, angle: Float, ticks: Float): Boolean {
        select(id,batch)
        val renderer = decals ?: return false
        val def = content.units.getValue(id)
        val a = resources.units.getValue(id)
        val image = atlas.units.getValue(id)
        val owner = MatchPlayerColors.activePaletteRgb()[seat]
        val old = saved.set(batch.transformMatrix)
        val color = batch.packedColor
        val program = batch.shader
        val dimension = max(image.regionWidth,image.regionHeight) * a.imageScale
        val spread = a.visuals?.limbs?.maxOfOrNull { hypot(it.x,it.y) * a.imageScale * 2.6 } ?: 0.0
        val reach = atlas.turrets[id]?.regionHeight?.times(a.turretImageScale) ?: 0.0
        val scale = (.76 * min(area.width,area.height) / maxOf(1.0,dimension,spread,reach,a.displayRadius*2)).toFloat()
        val moving = pose == PreviewPose.MOVE
        val firing = pose == PreviewPose.ATTACK
        val step = if (moving) sin(ticks * .19f) else 0f
        val swing = if (firing) sin(ticks*.09f)*34f else sin(ticks*.025f)*8f
        val recoil = if (firing) (1f - ticks%26f/10f).coerceAtLeast(0f)*a.displayRadius.toFloat()*.18f else 0f
        val unit = UnitObservation("display","local",id,Position(0.0,0.0),angle.toDouble(),
            if (moving) def.movement.moveSpeed else 0.0,0.0,null,emptyList(),
            if (moving) MovementState.MOVING else MovementState.IDLE,
            health = def.maximumHealth, maxHealth = def.maximumHealth,
            turretHeading = (angle+swing).toDouble(), visualOverrides = sample)
        fun x(dx: Double, dy: Double) = (dx*MathUtils.cosDeg(angle)+dy*MathUtils.sinDeg(angle)).toFloat()
        fun y(dx: Double, dy: Double) = (dy*MathUtils.cosDeg(angle)-dx*MathUtils.sinDeg(angle)).toFloat()
        val turrets = buildList {
            for ((name,w) in a.weaponImages) {
                val path = w.imagePath ?: continue
                if (w.invisible) continue
                add(UnitSceneProjector.ProjectedTurret(name,path,w.imageScale,x(w.mountX+w.offsetX,w.mountY+w.offsetY-recoil),
                    y(w.mountX+w.offsetX,w.mountY+w.offsetY-recoil),-angle-swing,w.logicalSize))
            }
            if (a.weaponImages.isEmpty()) a.turretImagePath?.let {
                add(UnitSceneProjector.ProjectedTurret(null,it,a.turretImageScale,
                    x(a.turretMount.localX,a.turretMount.localY-recoil),y(a.turretMount.localX,a.turretMount.localY-recoil),
                    -angle-swing,null))
            }
        }
        val projected = UnitSceneProjector.ProjectedUnit(unit,a,0,false,owner,false,1f,1f,1f,1f,0f,0f,-angle,
            emptyList(),emptyList(),false,0f,0f,0f,null,emptyList(),emptyList(),null,turrets,emptyList(),null)
        fun sprite(region: TextureRegion?, dx: Float = 0f, dy: Float = 0f, rotation: Float = -angle,
                   factor: Double = a.imageScale, height: Float? = null) {
            if (region == null) return
            val w = (region.regionWidth * factor).toFloat()
            val h = height ?: (region.regionHeight * factor).toFloat()
            batch.draw(region,dx-w/2,dy-h/2,w/2,h/2,w,h,1f,1f,rotation)
        }
        try {
            batch.shader = shader
            batch.transformMatrix = transformed.set(old).translate(area.x+area.width/2,area.y+area.height/2+abs(step)*2,0f).scale(scale,scale,1f)
            batch.packedColor = Float.fromBits((Integer.reverseBytes(owner) ushr 8) or (1 shl 24))
            sprite(atlas.backs[id])
            def.mech?.legs?.forEachIndexed { i, leg ->
                val offset = if (i%2 == 0) step*5 else -step*5
                val fx = x(leg.x,leg.y+offset)
                val fy = y(leg.x,leg.y+offset)
                val ax = x(leg.attachX,leg.attachY)
                val ay = y(leg.attachX,leg.attachY)
                sprite(atlas.legs[id],(fx+ax)/2,(fy+ay)/2,MathUtils.atan2Deg(fy-ay,fx-ax)-90f,height = hypot(fx-ax,fy-ay))
                sprite(atlas.feet[id],fx,fy)
            }
            renderer.preview(unit,pose.state,ticks)
            if (!renderer.drawUnit(batch,projected,null)) {
                val frames = atlas.bodies.getValue(id)
                sprite(frames[if (moving) (ticks/7).toInt()%frames.size else 0])
                for (t in turrets) sprite(t.weaponName?.let { atlas.namedTurrets[id to it] } ?: atlas.turrets[id],
                    t.x,t.y,t.rotation,t.imageScale)
                sprite(atlas.rotors[id],rotation = ticks*17)
                for (arm in a.arms) if (!arm.hidden) sprite(atlas.wings[id to arm.slot],
                    x(arm.x,arm.y+step*2),y(arm.x,arm.y+step*2),-angle+arm.drawDirOffset.toFloat())
            }
            return true
        } finally {
            batch.transformMatrix = old
            batch.shader = program
            batch.packedColor = color
        }
    }

    private fun clearSelection() {
        selected = null
        sample = null
        decals = null
        atlas.dispose()
        atlas = BattlefieldAtlasStore()
    }

    override fun close() {
        clearSelection()
        shader?.dispose()
        shader = null
        icons.values.forEach { it?.dispose() }
        icons.clear()
    }
}
