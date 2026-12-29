package com.rustedwarfare.reforge.pc

import java.nio.file.Files
import java.nio.file.Path
import java.awt.Color
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.benchmarks.PathfindingCorridor
import com.rustedwarfare.reforge.core.content.*

internal object ModMechScene {
    private fun sprites(root: Path) {
        val ink = Color(14,25,36)
        val iron = Color(69,99,121)
        val light = Color(186,212,222)
        val flare = Color(255,180,54)
        val aqua = Color(72,247,255)
        fun paint(name: String, w: Int, h: Int, block: Graphics2D.() -> Unit) {
            val image = BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            try { g.block() } finally { g.dispose() }
            check(ImageIO.write(image,"png",root.resolve("$name.png").toFile()))
        }
        fun Graphics2D.box(c: Color,x: Int,y: Int,w: Int,h: Int) {
            color = c
            fillRect(x,y,w,h)
        }
        fun Graphics2D.disc(c: Color,x: Int,y: Int,r: Int) {
            color = c
            fillOval(x-r,y-r,r*2,r*2)
        }
        paint("pod",160,68) {
            repeat(2) { i ->
                translate(i*80,0)
                color = ink
                fillRoundRect(3,3,74,62,26,26)
                color = iron
                fillRoundRect(7,7,66,54,21,21)
                box(ink,14,7,10,54)
                for (y in 12..54 step 6) box(light,15,y,8,2)
                box(light,26,8,32,52)
                box(iron,30,13,32,42)
                box(ink,61,15,10,38)
                box(if (i == 0) aqua else flare,64,19,4,30)
                for (y in listOf(14,48)) box(if (i == 0) flare else aqua,5,y,8,5)
                disc(ink,40,34,19)
                disc(iron,40,34,16)
            }
        }
        paint("plate",78,70) {
            for (y in listOf(1,53)) {
                box(ink,13,y,48,16)
                box(Color.GREEN,16,y+2,42,11)
                box(Color.WHITE,21,y+3,20,2)
            }
            disc(Color.GREEN,39,35,14)
        }
        paint("badge",78,70) {
            for (y in listOf(5,57)) for (x in 44..52 step 4) box(ink,x,y,2,7)
        }
        paint("signal",24,24) {
            disc(ink,12,12,11)
            disc(flare,12,12,9)
            box(ink,10,5,4,14)
            box(ink,5,10,14,4)
        }
        paint("gun",36,106) {
            translate(0,106)
            rotate(-Math.PI/2)
            box(ink,45,10,61,16)
            box(light,55,13,48,10)
            box(ink,88,7,16,22)
            box(iron,91,10,10,16)
            box(flare,98,11,3,14)
            disc(ink,53,18,16)
            disc(light,53,18,13)
            disc(iron,53,18,9)
            disc(aqua,53,18,5)
        }
        paint("arm",92,22) {
            repeat(2) { i ->
                translate(i*46,0)
                box(ink,1,1,44,20)
                box(iron,4,4,38,14)
                box(light,6,5,30,4)
                for (x in 19..35 step 5) box(if (i == 0) aqua else flare,x,11,3,5)
                disc(ink,10,11,7)
                disc(light,10,11,4)
            }
        }
        paint("brace",28,32) {
            for (x in listOf(0,14)) {
                box(ink,x,0,14,32)
                box(iron,x+3,1,8,30)
                box(light,x+5,2,2,27)
            }
        }
        paint("boot",32,18) {
            box(ink,0,0,32,18)
            box(light,3,3,26,12)
            box(iron,6,5,18,9)
            for (x in 10..20 step 5) box(ink,x,7,3,5)
        }
        paint("link",14,32) {
            box(ink,0,0,14,32)
            box(iron,3,0,8,32)
            box(light,4,2,3,27)
        }
        paint("aura",112,96) {
            for (i in 0..16) {
                color = Color(4,13,21,20)
                fillOval(i,i,112-2*i,96-2*i)
            }
        }
        paint("pulse",128,64) {
            for (frame in 0..1) {
                translate(frame*64,0)
                for (r in 30 downTo 2) disc(Color(255,255,255,if (frame == 0) 15 else 7),32,32,r)
                for (j in 0..11) {
                    rotate(Math.PI/6,32.0,32.0)
                    box(Color(255,255,255,190),31,3,2,if (frame == 0) 17 else 6)
                    box(Color.WHITE,34,6,1,4)
                }
                disc(Color.WHITE,32,32,if (frame == 0) 9 else 4)
            }
        }
    }

    private val mech = """
        [core]
        mass: 3000
        name: sentinel
        maxHp: 900
        radius: 30
        fogOfWarSightRange: 24
        effectOnDeath: CUSTOM:blast
        [graphics]
        total_frames: 2
        image: pod.png
        image_turret: gun.png
        [attack]
        canAttack: true
        canAttackFlyingUnits: false
        canAttackLandUnits: true
        canAttackUnderwaterUnits: false
        turretSize: 50
        turretTurnSpeed: 8
        maxAttackRange: 238
        shootDelay: 48
        [turret_1]
        x: 0
        y: 0
        canShoot: true
        projectile: 1
        turnSpeedAcceleration: 1
        shoot_flame: CUSTOM:flash
        [projectile_1]
        directDamage: 35
        life: 80
        speed: 10
        trailEffect: CUSTOM:ion
        explodeEffect: CUSTOM:blast
        [movement]
        movementType: LAND
        moveSpeed: 2
        moveAccelerationSpeed: 0.24
        moveDecelerationSpeed: 0.3
        maxTurnSpeed: 4.1
        turnAcceleration: 0.25
        moveSlidingMode: false
        moveIgnoringBody: false
        [arm_1]
        image_end: arm.png
        total_frames: 2
        image_leg: brace.png
        x: -53
        y: 14
        attach_x: -29
        attach_y: 12
        drawDirOffset: 90
        [arm_2]
        image_end: arm.png
        total_frames: 2
        image_leg: brace.png
        x: 53
        y: 14
        attach_x: 29
        attach_y: 12
        drawDirOffset: 90
        [leg_1]
        image_leg: link.png
        image_end: boot.png
        x: -46
        y: -29
        attach_y: -18
        attach_x: -25
        drawDirOffset: 90
        [leg_2]
        image_leg: link.png
        image_end: boot.png
        x: 46
        y: -29
        attach_y: -18
        attach_x: 25
        drawDirOffset: 90
        [animation_walk]
        onActions: move
        pingPong: true
        blendIn: 2
        blendOut: 2
        arm1_0: {dir:-20, x:-6}
        arm1_14: {dir:18, x:9, frame:1}
        arm2_14: {dir:18, y:-5, x:-9}
        leg1_0: {x:-10, dir:-20}
        leg1_.2s: {x:8, dir:12}
        leg2_14: {x:-10, dir:18}
        body_14: {dir:-6, y:3, frame:1}
        effect_.15s: {name:CUSTOM|nova, x:-62, y:28}
        [effect_nova]
        stripIndex: shockwave
        animateFrameStart: 0
        animateFrameEnd: 15
        animateFrameSpeed: 1
        animateFramePingPong: true
        life: 18
        lifeRandom: 3
        xSpeedRelativeRandom: 1
        scaleFrom: 2
        scaleTo: 3
        color: #68ffee
        [animation_kick]
        onActions: attack
        blendIn: 2
        blendOut: 4
        arm1_0: {dir:10}
        arm1_7: {dir:36, x:-4, frame:1}
        arm1_18: {dir:0}
        arm2_7: {dir:-36, y:-5, frame:1}
        arm2_18: {dir:0}
        leg1_7: {x:-7, dir:16}
        leg2_7: {x:-7, dir:-16}
        body_7: {x:-6, scale:1.04, frame:1}
        body_18: {x:0, scale:1, frame:0}
        turret1_7: {y:-7}
        turret1_18: {y:0}
        [decal_shadow]
        image: aura.png
        layer: shadow
        yOffsetRelative: -6
        [decal_team]
        imageStack: plate.png, badge.png
        teamColors: true
        layer: afterBody
        order: 3
        [decal_indicator]
        image: signal.png
        isVisible: if self.hp > 500
        yOffsetRelative: -45
        layer: onTop
        onlyWhileAlive: true
        onlyOnNonPreview: true
        [effect_flash]
        image: pulse.png
        total_frames: 2
        color: #ffab37
        life: 18
        scaleFrom: 0.55
        scaleTo: 1.65
        fadeOut: true
        alsoEmitEffects: CUSTOM:ground
        [effect_ground]
        image: pulse.png
        total_frames: 2
        color: #73ddff
        xOffsetRelative: 12
        yOffsetRelative: -25
        drawUnderUnits: true
        life: 28
        scaleFrom: 1
        scaleTo: 2.9
        alpha: 0.9
        fadeOut: true
        [effect_ion]
        image: pulse.png
        total_frames: 2
        life: 8
        scaleFrom: 0.26
        scaleTo: 0.1
        color: #e4ff84
        [effect_blast]
        image: pulse.png
        total_frames: 2
        life: 25
        scaleFrom: 0.8
        scaleTo: 2.6
        hSpeed: 0.6
        color: #ff8030
        alsoEmitEffects: CUSTOM:ground
    """.trimIndent()

    fun writeSpritesAndUnits(root: Path) {
        sprites(root)
        Files.writeString(root.resolve("mod-info.txt"),"[mod]\ntitle: Sentinels")
        Files.writeString(root.resolve("one.ini"),mech)
        Files.writeString(root.resolve("two.ini"),mech.replace("sentinel","shield").replace("900","460"))
    }

    fun prepare(root: Path): Scenario {
        writeSpritesAndUnits(root)
        val giant = BufferedImage(3200,1360,BufferedImage.TYPE_INT_ARGB)
        val canvas = giant.createGraphics()
        canvas.drawImage(ImageIO.read(root.resolve("pod.png").toFile()),0,0,3200,1360,null)
        canvas.dispose()
        check(ImageIO.write(giant,"png",root.resolve("giant.png").toFile()))
        val titan = mech.substringBefore("[attack]").replace("sentinel","titan")
            .substringBefore("effectOnDeath") + """
                [graphics]
                image: giant.png
                total_frames: 2
                scaleImagesTo: 100
                imageScale: 0.8
                animation_moving_start: 0
                animation_moving_end: 1
                animation_moving_speed: 7
                animation_attack_start: 1
                animation_attack_end: 1
                animation_attack_speed: 8
            """.trimIndent() + "\n[attack]\n" + mech.substringAfter("[attack]").substringBefore("[arm_1]")
                .replace("shoot_flame: CUSTOM:flash","").replace("trailEffect: CUSTOM:ion","")
                .replace("explodeEffect: CUSTOM:blast","")
        Files.writeString(root.resolve("titan.ini"),titan)
        Files.writeString(root.resolve("sample.ini"),
            "[core]\nname: sample\nmaxHp: 900\nmass: 30\nradius: 30\n[graphics]\nimage: pod.png\ntotal_frames: 2")
        val heavy = BufferedImage(640,640,BufferedImage.TYPE_INT_RGB)
        val jpeg = root.resolve("heavy.jpeg")
        check(ImageIO.write(heavy,"jpeg",jpeg.toFile()))
        repeat(320) { n ->
            Files.copy(jpeg,root.resolve("ship$n.jpg"))
            Files.writeString(root.resolve("ship$n.ini"),
                "[core]\nname: ship$n\nmaxHp: 100\nmass: 20\nradius: 8\n[graphics]\nimage: ship$n.jpg\nimageScale: 0.04")
        }
        val result = ContentLoader.loadContentPack(root)
        check(result is ContentResult.Success) { result.toString() }
        val w = 24
        val h = 16
        val tiles = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID)).buildMap().tileSets
        val map = MapDefinition(w,h,20,20,tiles,IntArray(w*h) { 1 },BlockingGrid(w,h,BooleanArray(w*h)))
        val spawns = listOf(UnitSpawn("alpha","p1","sentinel",Position(84.0,160.0),90.0),
            UnitSpawn("beta","p2","shield",Position(380.0,160.0),270.0))
        return Scenario("mech",map,result.value.units,listOf(Player("p1", PlayerControl.LOCAL,"a"),
            Player("p2", PlayerControl.NONE,"b")),spawns,
            CoordinateModel("p001.coordinate.v1","2d","x-right","y-down","top-left","world-unit","double","ieee754-binary64"),
            TimeModel("p001.time.v1","sim-tick","ieee754-binary64","fixed-explicit-delta"),
            MovementContract(16.0,4.0),combatContract = CombatContract(90901,-1,mapOf("alpha" to 1L,"beta" to 2L),3L))
    }
}
