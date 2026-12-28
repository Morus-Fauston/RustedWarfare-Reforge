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

    private fun inspectNative(extra: String, check: (SimulationContext) -> Unit) = pack { root ->
        Files.writeString(root.resolve("unit.ini"),
            "[core]\nname: beacon\nmass: 45\nmaxHp: 100\nradius: 5\nisPickableStartingUnit:true\n" + extra)
        val audit = ContentLoader.diagnoseContentPacks(listOf(root))
        val unit = assertNotNull(audit.content,audit.issues.toString()).units.getValue("beacon")
        val scene = CombatTestContent.scenario().copy(unitDefinitions = mapOf("beacon" to unit),
            units = listOf(UnitSpawn("a","p1","beacon",Position(110.0,210.0),0.0),
                UnitSpawn("b","p2","beacon",Position(220.0,210.0),180.0)))
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try { check(ctx) } finally { ctx.close() }
    }

    @Test fun removedOverlayHasNoWreckButDeclaredWreckKeepsItsDecals() {
        for (wreck in listOf("NONE","unit.png")) inspectNative("isUnselectable:true\n[graphics]\nimage:unit.png\nimage_wreak:$wreck\n" +
            "[decal_notice]\nimage:unit.png\nlayer:beforeUI\n[hiddenAction_end]\nautoTrigger:if self.hp>0\ndeleteSelf:true") { ctx ->
            fun mask() = ctx.observePlayer(ctx.world,"p1").units.first { it.unitId == "a" }.visibleDecals
            assertEquals(1L, mask())
            ctx.advance(Step(0,1.0,"sim-tick"))
            assertFalse(ctx.units.getValue("a").alive)
            assertEquals(if (wreck == "NONE") 0L else 1L, mask())
        }
    }

    @Test fun captionUsesOwnStateAndNeverExposesRawExpressionsOrBlankIcons() =
        inspectNative("[graphics]\nimage:unit.png\n[action_gain]\ntext:Charge\ntext_zh:充能[%{self.hp}]\\n%{select(self.hp>50,'OK','LOW')}\n" +
            "addResources:ammo=1\n[action_cell]\ntext:\ndescription_zh:电池\\n详细\naddResources:ammo=2\n" +
            "[action_safe]\ntext:%{self.shield/self.shield}\naddResources:ammo=3\n" +
            "[action_opaque]\ntext:%{unknownDisplay()}\naddResources:ammo=4\n" +
            "[action_random]\ntext:%{rnd(1,2)}\naddResources:ammo=5") { ctx ->
            fun labels(zh: Boolean = true) = ctx.observePlayer(ctx.world,"p1").units.first { it.unitId == "a" }.unitActions!!.actions.associate { it.name to (if (zh) it.titleZh ?: it.title else it.title) }
            assertEquals("充能[100]\nOK",labels()["gain"])
            assertEquals("Charge",labels(false)["gain"])
            assertEquals("电池",labels()["cell"])
            assertEquals("safe",labels()["safe"])
            assertEquals("opaque",labels()["opaque"])
            assertEquals("random",labels()["random"])
            ctx.units.getValue("a").health = 25.0
            ctx.advance(Step(0,1.0,"sim-tick"))
            assertEquals("充能[25]\nLOW",labels()["gain"])
        }

    @Test fun nativeFacingUsesOneCellOfTheBodySheet() = pack { root ->
        Files.writeString(root.resolve("unit.ini"),
            "[core]\nname: scout\nmass: 25\nmaxHp: 200\nradius: 7\nisPickableStartingUnit:true\n" +
            "[graphics]\nimage:unit.png\nframe_width:2\nframe_height:8\nrotate_with_direction:false\n" +
            "animation_direction_units:-90\nanimation_direction_strideX:1\nanimation_direction_starting:90\n[attachment_radar]\nx:0\ny:0\n")
        val audit = ContentLoader.diagnoseContentPacks(listOf(root))
        val unit = assertNotNull(audit.content,audit.issues.toString()).units.getValue("scout")
        assertEquals(4,unit.totalFrames)
        kotlin.test.assertNull(assertNotNull(unit.attachmentLayout).slotImagePath)
        val grid = assertNotNull(unit.visuals?.sheet)
        assertEquals(false,grid.rotate)
        assertEquals(listOf(3,2,1,0), (0..3).map { grid.cell(0,it*90.0) })
        val forward = grid.copy(interval=90f,start=0f)
        assertEquals(listOf(0,1,2,3), (0..3).map { forward.cell(0,it*90.0) })
        for (angle in -360..360) {
            assertEquals(forward.cell(0,angle.toDouble()),forward.copy(start=360f).cell(0,angle.toDouble()))
        }
        val vertical = grid.copy(columns=2,rows=4,interval=90f,start=360f,strideX=0,strideY=1)
        assertEquals(listOf(1,3,5,7), (0..3).map { vertical.cell(1,it*90.0) })
    }

    @Test fun nativeFrameUsesObservationAndOptionalArtReportsFallback() = pack { root ->
        Files.writeString(root.resolve("unit.ini"),
            "[core]\nname: tower\nmass: 25\nmaxHp: 200\nradius: 7\nisPickableStartingUnit: true\n" +
            "[graphics]\nimage: unit.png\nanimation_idle_start: 0\nanimation_idle_end: 2\n" +
            "[decal_meter]\nimage: SHADOW:unit.png\ntotal_frames: 4\nframe: min(self.hp/80+self.speed,3)\nxOffsetAbsolute: self.hp/16\nyOffsetAbsolute: -2*6\n" +
            "[effect_glow]\ncolor: yellow\nalsoEmitEffects: ,\n[decal_off]\nlayer: inactive\nimage: unit.png")
        val audit = ContentLoader.diagnoseContentPacks(listOf(root))
        val unit = assertNotNull(audit.content,audit.issues.toString()).units.getValue("tower")
        assertTrue(audit.issues.any { it.field == "animation_idle_end" })
        assertEquals(0xffff00,unit.visuals!!.effects.getValue("glow").rgb)
        val scene = CombatTestContent.scenario().copy(unitDefinitions = mapOf("tower" to unit),
            units = listOf(UnitSpawn("a","p1","tower",Position(110.0,210.0),0.0),
                UnitSpawn("b","p2","tower",Position(220.0,210.0),180.0)))
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            val sample = ctx.observePlayer(ctx.world,"p1").units.first { it.unitId == "a" }
            assertEquals(1L,sample.visibleDecals)
            val decal = sample.visualOverrides!!.decals.getValue(0)
            assertEquals(2,decal.frame)
            assertEquals(12.5f,decal.dx)
            assertEquals(-12f,decal.dy)
        } finally { ctx.close() }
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
            assertEquals(root.resolve("foot.png"),limb.image?.path)
            assertEquals(root.resolve("shaft.png"),limb.joint?.path)
        }
        val scene = CombatTestContent.scenario().copy(unitDefinitions = mapOf("sentinel" to unit),
            units = listOf(UnitSpawn("a","p1","sentinel",Position(110.0,210.0),90.0),
                UnitSpawn("b","p2","sentinel",Position(220.0,210.0),90.0)))
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            val sample = ctx.observePlayer(ctx.world,"p1").units.first { it.unitId == "a" }
            assertEquals(3L,sample.visibleDecals)
            assertEquals("Atlas",sample.copy(visualOverrides = UnitVisualObservation("Atlas",2L)).customDisplayName)
        } finally { ctx.close() }
        val plain = assertIs<InitResult.Accepted>(SimulationContext.initialize(CombatTestContent.scenario())).context
        try { assertNull(plain.observePlayer(plain.world,"p1").units.first().visualOverrides) }
        finally { plain.close() }
    }

    @Test fun nativeVisualParametersAreSampledFromEachObservation() = pack { root ->
        fun read(expression: String) = Files.writeString(root.resolve("unit.ini"),
            "[core]\nname: sentinel\nmass: 21\nmaxHp: 180\nradius: 8\nisPickableStartingUnit: true\n" +
            "[graphics]\nimage: unit.png\nimage_shadow: AUTO\n[leg_1]\nx: 2\ny: 0\nhidden: true\n" +
            "[decal_mark]\nimage: SHARED:area_guide.png\nalpha: 0.2+cos(self.dir)*0.2\n" +
            "imageScaleX: $expression\nimageScaleY: self.hp/90\nimageScale: max(1,self.hp/120)\n" +
            "[animation_wave]\nonActions: idle\nleg1_2: {height: 3}\n" +
            "[effect_flare]\nimage: unit.png\ntotal_frames: 3\nlife: -2\nalpha: 4\ndirOffsetRandom: -6\n" +
            "[action_flash]\nspawnEffects: CUSTOM: FlAre ")
        read("sin(self.dir+90)/0.5")
        val audit = ContentLoader.diagnoseContentPacks(listOf(root))
        val unit = assertNotNull(audit.content,audit.issues.toString()).units.getValue("sentinel")
        val rig = assertNotNull(unit.visuals)
        val effect = rig.effects.getValue("flare")
        assertTrue(rig.autoShadow)
        assertEquals(1f,effect.alpha)
        assertEquals(1f,effect.life)
        assertEquals(6f,effect.sequence?.jitter?.get("dirOffsetRandom"))
        assertEquals(listOf("flare"),rig.hooks["mod-action:flash"])
        assertEquals("height",rig.animations.single().tracks.single().channel)
        val scene = CombatTestContent.scenario().copy(unitDefinitions = mapOf("sentinel" to unit),
            units = listOf(UnitSpawn("a","p1","sentinel",Position(110.0,210.0),0.0),
                UnitSpawn("b","p2","sentinel",Position(220.0,210.0),180.0)))
        val init = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(init,init.toString()).context
        try {
            val sample = ctx.observePlayer(ctx.world,"p1").units.first { it.unitId == "a" }
            assertEquals(1L,sample.visibleDecals)
            val mark = assertNotNull(sample.visualOverrides?.decals?.get(0))
            assertEquals(1.5f,mark.scale)
            assertEquals(2f,mark.scaleX)
            assertEquals(2f,mark.scaleY)
            assertEquals(0.4f,mark.alpha)
        } finally { ctx.close() }
        read("self.unknown")
        assertNull(ContentLoader.diagnoseContentPacks(listOf(root)).content)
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
            "unit.png," to "missing.png,", "onActions: move" to "onActions: missingAction", "life: 30" to "life: NaN")) {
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
