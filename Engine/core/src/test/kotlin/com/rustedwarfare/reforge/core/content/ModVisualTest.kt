package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.*

class ModVisualTest {
    private fun pack(test: (Path) -> Unit) {
        val root = Files.createTempDirectory("custom-bank").toRealPath()
        try {
            Files.write(root.resolve("mod-info.txt"), "[mod]\ntitle: Metals".toByteArray())
            val image = java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            javax.imageio.ImageIO.write(image, "png", root.resolve("unit.png").toFile())
            test(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun decorationNeverChangesGaitOrBreaksAnObservation() = pack { root ->
        Files.copy(root.resolve("unit.png"),root.resolve("foot.png"))
        Files.copy(root.resolve("unit.png"),root.resolve("shaft.png"))
        val legs = (1..4).joinToString("\n") { "[leg_$it]\nx: $it\ny: 1" }
        val core = "[core]\nname: sentinel\nmaxHp: 200\nradius: 6\nmass: 40\nimage: unit.png\n" +
            "[movement]\nmovementType: LAND\n" + legs.replace("[leg_1]","[leg_1]\nimage_leg: shaft.png\nimage_foot: foot.png")
        fun load(extra: String): UnitDefinition {
            Files.writeString(root.resolve("unit.ini"),core + "\n" + extra)
            val pack = ContentLoader.loadContentPack(root)
            return assertIs<ContentResult.Success<LoadedContentPack>>(pack,pack.toString()).value.units.getValue("sentinel")
        }
        val base = load("")
        assertEquals(MechKind.FOUR_LEGGED,base.mech?.kind)
        val unit = load("[effect_flash]\nlife: 20\n[decal_fault]\nimage: unit.png\nisVisible: if self.hp / self.shield > 1\n" +
            "[decal_ok]\nimage: unit.png\nisVisible: if self.hp > 0")
        assertEquals(base.mech?.kind,unit.mech?.kind)
        assertEquals(base.mech?.legs,unit.mech?.legs)
        val limbs = assertNotNull(unit.visuals).limbs
        assertEquals(4,limbs.size)
        for (limb in limbs) {
            assertEquals(root.resolve("foot.png"),limb.image.path)
            assertEquals(root.resolve("shaft.png"),limb.joint?.path)
        }
        val scene = CombatTestContent.scenario().copy(unitDefinitions = mapOf("sentinel" to unit),
            units = listOf(UnitSpawn("a","p1","sentinel",Position(110.0,210.0),90.0),
                UnitSpawn("b","p2","sentinel",Position(220.0,210.0),90.0)))
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            val sample = ctx.observePlayer(ctx.world,"p1").units.first { it.unitId == "a" }
            assertEquals(2L,sample.visibleDecals)
            assertEquals("Atlas",sample.copy(visualOverrides = UnitVisualObservation("Atlas",2L)).customDisplayName)
        } finally { ctx.close() }
        val plain = assertIs<InitResult.Accepted>(SimulationContext.initialize(CombatTestContent.scenario())).context
        try { assertNull(plain.observePlayer(plain.world,"p1").units.first().visualOverrides) }
        finally { plain.close() }
    }

    @Test fun rigAndReferences() = pack { root ->
        val text = """
            [core]
            name: sentinel
            maxHp: 200
            radius: 8
            mass: 20
            effectOnDeath: CUSTOM:pulse
            [graphics]
            image: unit.png
            total_frames: 2
            [arm_1]
            image_end: unit.png
            total_frames: 2
            x: -12
            y: 4
            [arm_2]
            copyFrom: 1
            x: 12
            [animation_stride]
            onActions: move
            pingPong: true
            blendOut: 0
            blendIn: 1
            arm1_0s: {x:0, dir:-12}
            arm1_1s: {x:8, dir:35, frame:1}
            body_1s: {scale:1.2, alpha:0.9, frame:1}
            [decal_emblem]
            imageStack: unit.png, unit.png
            isVisible: if self.hp > 100
            basePositionFromLegEnd: arm1
            teamColors: true
            [effect_pulse]
            image: unit.png
            fadeInTime: 0s
            life: 30
            alsoEmitEffects: CUSTOM:pulse
            [hiddenAction_start]
            autoTriggerOnEvent: created
            playAnimation: stride
            spawnEffects: CUSTOM:pulse
        """.trimIndent()
        fun load(value: String): ContentResult<LoadedContentPack> {
            Files.writeString(root.resolve("unit.ini"), value)
            return ContentLoader.loadContentPack(root)
        }
        val pack = load(text)
        val unit = assertIs<ContentResult.Success<LoadedContentPack>>(pack,pack.toString()).value.units.getValue("sentinel")
        val rig = assertNotNull(unit.visuals)
        assertEquals(rig.limbs[0].image,rig.limbs[1].image)
        assertEquals(2,rig.decals.single().images.size)
        assertEquals("stride",rig.actions["start"])
        assertEquals(1,rig.effects.size)
        assertEquals(60f,rig.animations.single().duration)
        for ((from,to) in listOf("arm1_" to "arm3_", "End: arm1" to "End: leg4", "CUSTOM:pulse" to "CUSTOM:bad",
            "frame:1" to "frame:3", "playAnimation: stride" to "playAnimation: missing", "self.hp" to "self.ghost",
            "unit.png," to "missing.png,", "onActions: move" to "onActions: missingAction", "life: 30" to "life: -1")) {
            assertIs<ContentResult.Failure>(load(text.replace(from,to)),from)
        }
    }

    @Test fun fitSpriteGridFrameAndTimedEmissions() = pack { root ->
        val text = """
            [core]
            name: probe
            maxHp: 200
            radius: 9
            mass: 42
            [graphics]
            total_frames: 2
            image: unit.png
            imageScale: 0.5
            scaleImagesTo: 40
            animation_moving_start: 0
            animation_moving_end: 1
            animation_moving_speed: 4
            animation_moving_pingPong: true
            [arm_1]
            image_end: unit.png
            [animation_pose]
            onActions: idle
            KeyframeTimeScale: 2
            arm1_0: {x:-1}
            arm1_.2s: {x:9}
            effect_3: {name:CUSTOM:pulse,x:3,y:2}
            [decal_beacon]
            image: unit.png
            imageScaleX: 2
            imageScaleY: 0.5
            frame_width: 4
            frame_height: 4
            frame: 3
            [effect_pulse]
            life: 28
            stripIndex: 1
            frameIndex: 1
            animateFrameStart: 1
            animateFrameEnd: 4
            animateFrameSpeed: 0.5
            animateFramePingPong: true
            lifeRandom: 2
            ySpeedRelativeRandom: 1
        """.trimIndent()
        Files.writeString(root.resolve("probe.ini"),text)
        val result = ContentLoader.loadContentPack(root)
        val unit = assertIs<ContentResult.Success<LoadedContentPack>>(result,result.toString()).value.units.getValue("probe")
        assertEquals(5.0,unit.imageScale)
        assertEquals(9.0,unit.radius)
        val rig = assertNotNull(unit.visuals)
        assertEquals(4,rig.decals.single().images.single().frames)
        assertEquals(2,rig.animations.size)
        assertEquals(24f,rig.animations.single { it.name=="pose" }.duration)
    }
}
